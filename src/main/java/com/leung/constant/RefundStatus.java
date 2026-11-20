package com.leung.constant;

/** 退款未知结果进入REVIEW仍占用订单，不能重新申请一笔退款。这里只定义规则，不运行退款。 */
public enum RefundStatus {
    /** 申请已记录，等待后续处理器。 */
    PENDING,
    /** 后续处理器正在执行同一个refundNo。 */
    PROCESSING,
    /** 结果未知、待核查，租约过期也不能放开第二笔退款。 */
    REVIEW,
    /** 已确认退款成功。 */
    SUCCEEDED,
    /** 已确认不会退款的明确失败，不能把网络超时当成失败。 */
    FAILED;

    public boolean canTransitionTo(RefundStatus target) {
        if (target == null || target == this) return false;
        switch (this) {
            case PENDING: return target == PROCESSING;
            case PROCESSING: return target == PENDING || target == REVIEW || target == SUCCEEDED || target == FAILED;
            // 恢复必须以后续查到的渠道事实或人工核查为依据，不是到期自动解除占位。
            case REVIEW: return target == PENDING || target == SUCCEEDED || target == FAILED;
            default: return false;
        }
    }

    public void requireTransitionTo(RefundStatus target) {
        if (!canTransitionTo(target)) throw new IllegalStateException("不允许退款流水状态迁移：" + this + " -> " + target);
    }
}
