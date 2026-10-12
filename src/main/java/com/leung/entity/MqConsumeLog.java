package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 消息幂等表。msg_id 上的唯一索引是"消息级重复"的闸门。
 *
 * <p>它和 tb_voucher_order 的 uk_user_voucher 是一对：
 * 前者拦"同一条消息被消费两次"，后者拦"同一个用户下了两单"。
 * 前者是代码维护的，可能被清理；后者是数据本身的约束，删不掉也绕不过。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_mq_consume_log")
public class MqConsumeLog implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 消息唯一键。用 orderId，不用 offset —— offset 在 rebalance、topic 重建后会变 */
    private String msgId;

    private String topic;

    /** 靠 DB 的 DEFAULT CURRENT_TIMESTAMP 填，走不到 MetaObjectHandler */
    private LocalDateTime consumeTime;
}
