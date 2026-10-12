package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;

/**
 * 死信消息表。create_time 靠列上的 DEFAULT CURRENT_TIMESTAMP（MyBatis-Plus 插入会跳过 null 字段）。
 * 它是给人排查用的 append-only 表，不承担业务幂等，所以 msg_id 上没有唯一索引。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_mq_dead_letter")
public class MqDeadLetter implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /** 消息唯一键（用 orderId） */
    private String msgId;

    /** 原始 topic */
    private String topic;

    /** 原始消息体 */
    private String payload;

    /** 失败原因 */
    private String errorMsg;

    /** 已重试次数 */
    private Integer retryCount;

    /** 0 待处理 1 已重投 2 已忽略 */
    private Integer status;
}
