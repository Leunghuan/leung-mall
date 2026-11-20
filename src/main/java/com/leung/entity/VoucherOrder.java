package com.leung.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_voucher_order")
public class VoucherOrder implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键
     */
    @TableId(value = "id", type = IdType.INPUT)
    private Long id;

    /**
     * 下单的用户id
     */
    private Long userId;

    /**
     * 购买的代金券id
     */
    private Long voucherId;

    /** 新版完整快照为1，历史记录为NULL；不能把当前券价回填成历史成交价。 */
    private Integer snapshotVersion;
    /** 本订单应付金额快照，单位分。 */
    private Long payAmount;
    /** 券抵扣金额快照，单位分，不是退款金额。 */
    private Long voucherValue;
    /** 下单时店铺ID及名称快照，后续不随券迁店或店铺改名重算。 */
    private Long shopId;
    private String shopName;
    /** 下单时券名称，查询历史订单不回查当前券名替换它。 */
    private String voucherTitle;
    /** 核销有效期快照：[useBeginTime,useEndTime)，与支付expireAt分开。 */
    private LocalDateTime useBeginTime;
    private LocalDateTime useEndTime;

    /** 只判断历史内容完整，不因券已经过期而变成“快照缺失”。 */
    public boolean hasCompleteSnapshot() {
        if (!Integer.valueOf(1).equals(snapshotVersion)) return false;
        com.leung.dto.OrderSnapshotDTO snapshot = new com.leung.dto.OrderSnapshotDTO();
        snapshot.setPayAmount(payAmount); snapshot.setVoucherValue(voucherValue);
        snapshot.setShopId(shopId); snapshot.setShopName(shopName); snapshot.setVoucherTitle(voucherTitle);
        snapshot.setUseBeginTime(useBeginTime); snapshot.setUseEndTime(useEndTime);
        return snapshot.validationError() == null;
    }

    /**
     * 支付方式 0：本地模拟；1：余额支付；2：支付宝；3：微信。模拟不冒充真实渠道。
     */
    private Integer payType;

    /**
     * 订单状态，1：未支付；2：已支付；3：已核销；4：已取消；5：退款中；6：已退款
     */
    private Integer status;

    /**
     * 下单时间
     */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    /**
     * 固定支付截止时间：订单实际创建时的 createTime 加十五分钟，按上海时间保存。
     * 与 Redis 预占时间不同；重复消费、查询、修改状态时都不能重新计算。
     * 数据库扩展期允许历史写入方留空，新版建单显式写入，迁移只补历史空值。
     */
    private LocalDateTime expireAt;

    /**
     * 支付时间
     */
    private LocalDateTime payTime;

    /**
     * 核销时间
     */
    private LocalDateTime useTime;

    /**
     * 退款时间
     */
    private LocalDateTime refundTime;

    /**
     * 取消时间（超时未支付被取消时写入）
     */
    private LocalDateTime cancelTime;

    /**
     * 更新时间
     */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;


}
