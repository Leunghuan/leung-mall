package com.leung.controller;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.Result;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.MqDeadLetter;
import com.leung.mapper.MqDeadLetterMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.task.ReconcileTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/** 死信重投 + 手动对账的运维入口。走 /admin/**，不经过登录拦截器，用 X-Admin-Token 鉴权 */
@Slf4j
@RestController
@RequestMapping("/admin/mq")
public class AdminMqController {

    @Value("${leung.admin-token:changeme}")
    private String adminToken;

    @Resource
    private MqDeadLetterMapper deadLetterMapper;
    @Resource
    private OrderMessageProducer producer;
    @Resource
    private ReconcileTask reconcileTask;

    /** 手动触发一次对账。定时任务 5 分钟一轮，运维不想等；内部自己加锁，不会和定时那轮撞车 */
    @PostMapping("/reconcile")
    public Result reconcile(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        if (!adminToken.equals(token)) {
            return Result.fail("无权访问");
        }
        reconcileTask.reconcile();
        return Result.ok("对账已执行，看日志里的 对账 行");
    }

    @PostMapping("/replay/{id}")
    public Result replay(@PathVariable("id") Long id,
                         @RequestHeader(value = "X-Admin-Token", required = false) String token) {
        if (!adminToken.equals(token)) {
            return Result.fail("无权访问");
        }

        MqDeadLetter row = deadLetterMapper.selectById(id);
        if (row == null) {
            return Result.fail("死信不存在");
        }
        if (row.getPayload() == null) {
            return Result.fail("该死信没有原始消息体，无法重投");
        }

        // 只有"待处理"的才能重投，防并发重复点击
        int updated = deadLetterMapper.update(null, Wrappers.<MqDeadLetter>lambdaUpdate()
                .set(MqDeadLetter::getStatus, 1)
                .eq(MqDeadLetter::getId, id)
                .eq(MqDeadLetter::getStatus, 0));
        if (updated == 0) {
            return Result.fail("该死信不是待处理状态");
        }

        OrderCreatedMessage msg = JSONUtil.toBean(row.getPayload(), OrderCreatedMessage.class);
        // 必须清零：不清的话消费者一看 round >= MAX_RETRY 就立刻丢回死信，重投等于没投
        msg.setRetryCount(0);
        producer.sendCreated(msg);

        log.warn("人工重投死信 id={} orderId={}", id, msg.getOrderId());
        return Result.ok(id);
    }
}
