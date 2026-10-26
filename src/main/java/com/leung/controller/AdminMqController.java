package com.leung.controller;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.dto.Result;
import com.leung.auth.RequirePermission;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.entity.MqDeadLetter;
import com.leung.mapper.MqDeadLetterMapper;
import com.leung.mq.OrderMessageProducer;
import com.leung.service.OrderReservationService;
import com.leung.entity.OrderReservation;
import com.leung.entity.AuthAudit;
import com.leung.mapper.AuthAuditMapper;
import com.leung.utils.UserHolder;
import com.leung.task.ReconcileTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/** 管理接口与其他接口使用同一套 Sa-Token 身份和 RBAC 校验。 */
@Slf4j
@RestController
@RequestMapping("/admin/mq")
@RequirePermission("admin:manage")
public class AdminMqController {

    @Resource
    private MqDeadLetterMapper deadLetterMapper;
    @Resource
    private OrderMessageProducer producer;
    @Resource
    private OrderReservationService reservations;
    @Resource
    private AuthAuditMapper audits;

    /**
     * 用 ObjectProvider 而不是 @Resource 直接注入。
     *
     * <p>ReconcileTask 带 {@code @ConditionalOnProperty(leung.task.enabled)}，压测时会被关掉；
     * 直接注入会让整个 Controller（连同死信重投接口）创建失败，应用直接起不来。
     * 这里是"能拿到就调，拿不到就明说"，所以压测期间死信重投照常可用，只有手动对账返回提示。
     */
    @Resource
    private ObjectProvider<ReconcileTask> reconcileTaskProvider;

    /** 手动对账与定时入口共享同一把锁和状态规则。 */
    @PostMapping("/reconcile")
    public Result reconcile() {
        ReconcileTask reconcileTask = reconcileTaskProvider.getIfAvailable();
        if (reconcileTask == null) {
            return Result.fail("对账任务已被 leung.task.enabled=false 关闭");
        }
        reconcileTask.reconcile();
        return Result.ok("对账已执行，看日志里的 对账 行");
    }

    @PostMapping("/replay/{id}")
    public Result replay(@PathVariable("id") Long id) {

        MqDeadLetter row = deadLetterMapper.selectById(id);
        if (row == null) {
            return Result.fail("死信不存在");
        }
        if (row.getPayload() == null) {
            return Result.fail("该死信没有原始消息体，无法重投");
        }

        if (row.getStatus() != 0) {
            return Result.fail("该死信不是待处理状态");
        }
        try {
            OrderCreatedMessage msg = JSONUtil.toBean(row.getPayload(), OrderCreatedMessage.class);
            OrderReservation reservation = reservations.register(msg);
            if (OrderReservation.REJECTED.equals(reservation.getState())) {
                audit(msg.getUserId(), id, "REPLAY_REJECTED");
                return Result.fail("该预占已终止，不能通过死信重投重新建单");
            }
            msg.setRetryCount(0);
            // 先取得确认再标记。确认后宕机可能再次投递，允许重复，由业务幂等处理。
            // 不能先标记再异步发送，否则发送失败或退出会使死信永久变成“已重投”。
            producer.sendCreatedConfirmed(msg);
            deadLetterMapper.update(null, Wrappers.<MqDeadLetter>lambdaUpdate()
                    .set(MqDeadLetter::getStatus, 1).eq(MqDeadLetter::getId, id).eq(MqDeadLetter::getStatus, 0));
            audit(msg.getUserId(), id, "REPLAY_CONFIRMED");
        } catch (Exception e) {
            audit(null, id, "REPLAY_FAILED");
            throw e;
        }

        log.warn("人工重投死信已获 Kafka 确认：id={}", id);
        return Result.ok(id);
    }

    private void audit(Long targetUserId, Long deadLetterId, String outcome) {
        AuthAudit audit = new AuthAudit();
        audit.setOperatorId(UserHolder.getUser().getId());
        audit.setTargetUserId(targetUserId == null ? UserHolder.getUser().getId() : targetUserId);
        audit.setAction("MQ_REPLAY");
        audit.setDetail("deadLetterId=" + deadLetterId + ",result=" + outcome);
        audits.insert(audit);
    }
}
