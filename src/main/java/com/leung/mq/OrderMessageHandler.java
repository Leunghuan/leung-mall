package com.leung.mq;

import cn.hutool.json.JSONUtil;
import com.leung.dto.mq.OrderCreatedMessage;
import com.leung.dto.mq.OrderDlqMessage;
import com.leung.service.IVoucherOrderService;
import com.leung.utils.RedisConstants;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 下单消息的统一入口：加锁 → 幂等落库 → 失败分流。
 * order.created 和 order.retry 两个 listener 都调它，保证"什么算可重试"只有一份判断。
 *
 * <p>先处理业务、成功了再 ack（顺序反了就是丢单）；DuplicateKeyException 一律当"已处理"，
 * 撞哪张唯一键都说明这单已经在库里了；可重试的进 order.retry，不可重试的进 order.dlq，
 * 两条路都必须"发出去了才 ack"。
 */
@Slf4j
@Component
public class OrderMessageHandler {

    /** 重试上限。退避 1s+2s+4s=7s，够覆盖"DB 抖一下"，再长机器重试也不会变好。 */
    public static final int MAX_RETRY = 3;

    /** 这些异常重试没有意义：抛出来就是永久性的 */
    private static final List<Class<? extends Exception>> NOT_RETRYABLE = Arrays.asList(
            DuplicateKeyException.class,
            IllegalArgumentException.class,
            NumberFormatException.class);

    @Resource
    private IVoucherOrderService voucherOrderService;
    @Resource
    private OrderMessageProducer producer;
    @Resource
    private RedissonClient redissonClient;

    /**
     * @param sourceTopic 这条消息是从哪个 topic 来的，进死信时要记下来
     */
    public void handle(String payload, Acknowledgment ack, String sourceTopic) {
        OrderCreatedMessage msg = parse(payload);

        // 关键字段缺失：消息体坏了，重试无意义，直接进死信
        if (msg == null || msg.getOrderId() == null || msg.getUserId() == null || msg.getVoucherId() == null) {
            log.error("消息体缺关键字段，转死信：payload={}", payload);
            producer.sendDlq(dlq(msg, sourceTopic, payload, "消息体缺订单号/用户/券 id", 0));
            ack.acknowledge();
            return;
        }

        // 锁必须在事务外：事务是方法返回之后才提交的，锁放在里面会在提交前就释放
        RLock lock = redissonClient.getLock(RedisConstants.LOCK_ORDER_KEY + msg.getUserId());
        try {
            if (!lock.tryLock(5, TimeUnit.SECONDS)) {
                // 不 ack，抛出去走分流：抢不到锁说明有人在处理同一个用户，等一下再来
                throw new IllegalStateException("获取下单锁超时：orderId=" + msg.getOrderId());
            }
            try {
                voucherOrderService.doCreateOrder(msg);
            } finally {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
            ack.acknowledge();
        } catch (DuplicateKeyException e) {
            log.info("订单已存在，跳过：orderId={}", msg.getOrderId());
            ack.acknowledge();
        } catch (Exception e) {
            if (isRetryable(e) && msg.round() < MAX_RETRY) {
                msg.nextRound();
                producer.sendRetry(msg);
                log.warn("落库失败，转入重试 round={} orderId={} 原因={}",
                        msg.round(), msg.getOrderId(), e.toString());
            } else {
                producer.sendDlq(dlq(msg, sourceTopic, payload, e.toString(), msg.round()));
                log.error("落库失败，转入死信 round={} orderId={}", msg.round(), msg.getOrderId(), e);
            }
            ack.acknowledge();
        }
    }

    private boolean isRetryable(Exception e) {
        for (Class<? extends Exception> type : NOT_RETRYABLE) {
            if (type.isInstance(e)) {
                return false;
            }
        }
        // 未知异常也重试到上限：三次都失败会进死信，比当场丢掉强
        return true;
    }

    private OrderCreatedMessage parse(String payload) {
        try {
            return JSONUtil.toBean(payload, OrderCreatedMessage.class);
        } catch (Exception e) {
            log.error("消息体无法解析：payload={}", payload, e);
            return null;
        }
    }

    private OrderDlqMessage dlq(OrderCreatedMessage msg, String sourceTopic, String payload,
                                String errorMsg, int round) {
        return OrderDlqMessage.builder()
                .orderId(msg == null ? null : msg.getOrderId())
                .originalTopic(sourceTopic)
                .payload(payload)
                .errorMsg(trim(errorMsg))
                .retryCount(round)
                .build();
    }

    /** error_msg 列是 VARCHAR(1024)，异常摘要可能很长 */
    private String trim(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 1000 ? s : s.substring(0, 1000);
    }
}
