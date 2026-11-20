package com.leung.constant;

/** 支付流水状态，不是订单数字状态；未知结果保持PENDING或REVIEW，不能凭超时认定失败。 */
public enum PaymentStatus {
    /** 等待处理，同一业务尝试沿用payNo。 */
    PENDING,
    /** 结果未知、待核查，仍阻止同订单创建另一笔支付。 */
    REVIEW,
    /** 已确认支付成功。 */
    SUCCEEDED,
    /** 已确认未扣款的明确失败，不能仅因请求超时就设置。 */
    FAILED,
    /** 已确认未扣款且关闭的尝试；不等同于订单状态4。 */
    CLOSED;

    public boolean canTransitionTo(PaymentStatus target) {
        if (target == null || target == this) return false;
        if (this == PENDING) return target == REVIEW || target == SUCCEEDED || target == FAILED || target == CLOSED;
        if (this == REVIEW) return target == PENDING || target == SUCCEEDED || target == FAILED || target == CLOSED;
        return false;
    }

    public void requireTransitionTo(PaymentStatus target) {
        if (!canTransitionTo(target)) throw new IllegalStateException("不允许支付流水状态迁移：" + this + " -> " + target);
    }
}
