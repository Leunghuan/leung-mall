package com.leung.constant;

/** 订单状态与合法迁移规则；这里只声明业务规则，不代表支付/核销/退款接口已经实现。 */
public enum OrderStatus {
    UNPAID(Codes.UNPAID, "未支付"), PAID(Codes.PAID, "已支付"),
    REDEEMED(Codes.REDEEMED, "已核销"), CANCELED(Codes.CANCELED, "已取消"),
    REFUNDING(Codes.REFUNDING, "退款中"), REFUNDED(Codes.REFUNDED, "已退款");

    private final int code;
    private final String description;
    OrderStatus(int code, String description) { this.code = code; this.description = description; }
    public int getCode() { return code; }
    public String getDescription() { return description; }

    public static OrderStatus fromCode(Integer code) {
        for (OrderStatus status : values()) if (Integer.valueOf(status.code).equals(code)) return status;
        throw new IllegalArgumentException("未知订单状态：" + code);
    }

    /** 相同状态是重复请求，不是一次新迁移；终态不能恢复到未支付。 */
    public boolean canTransitionTo(OrderStatus target) {
        if (target == null) return false;
        switch (this) {
            case UNPAID: return target == PAID || target == CANCELED;
            case PAID: return target == REDEEMED || target == REFUNDING;
            // 只有后续确认退款明确失败，才允许恢复PAID；结果未知必须留在REFUNDING。
            case REFUNDING: return target == REFUNDED || target == PAID;
            default: return false;
        }
    }

    public void requireTransitionTo(OrderStatus target) {
        if (!canTransitionTo(target)) throw new IllegalStateException("不允许订单状态迁移：" + this + " -> " + target);
    }


    /** SQL注解需要编译期常量；数字仅在此定义，枚举与Mapper共用，避免各处硬编码漂移。 */
    public static final class Codes {
        public static final int UNPAID = 1, PAID = 2, REDEEMED = 3, CANCELED = 4, REFUNDING = 5, REFUNDED = 6;
        private Codes() { }
    }
}
