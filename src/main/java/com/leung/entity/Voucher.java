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
@TableName("tb_voucher")
public class Voucher implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键
     */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 商铺id
     */
    private Long shopId;

    /**
     * 代金券标题
     */
    private String title;

    /**
     * 副标题
     */
    private String subTitle;

    /**
     * 使用规则
     */
    private String rules;

    /**
     * 支付金额，单位分，正整数；订单创建后按自己的金额快照结算。
     */
    private Long payValue;

    /**
     * 抵扣金额，单位分。
     */
    private Long actualValue;

    /**
     * 优惠券类型
     */
    private Integer type;

    /**
     * 优惠券类型
     */
    private Integer status;
    /** 固定核销有效期起点（含），按上海时间保存；不是秒杀开始时间。 */
    private LocalDateTime useBeginTime;
    /** 固定核销有效期终点（不含）；历史券留空时禁止新建订单，不能猜测使用期限。 */
    private LocalDateTime useEndTime;
    /**
     * 库存
     */
    @TableField(exist = false)
    private Integer stock;

    /**
     * 秒杀售卖开始时间，不是核销开始时间
     */
    @TableField(exist = false)
    private LocalDateTime beginTime;

    /**
     * 秒杀售卖结束时间，不是核销截止时间
     */
    @TableField(exist = false)
    private LocalDateTime endTime;

    /**
     * 创建时间
     */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;


    /**
     * 更新时间
     */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;


}
