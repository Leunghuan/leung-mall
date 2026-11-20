package com.leung.dto;

import lombok.Data;
import java.time.LocalDateTime;

/** 建单时从券和店铺一次联查出的内容；金额均为分，只使用数据库配置，不接受客户端报价。 */
@Data
public class OrderSnapshotDTO {
    private Long payAmount;
    private Long voucherValue;
    private Long shopId;
    private String shopName;
    private String voucherTitle;
    private LocalDateTime useBeginTime;
    private LocalDateTime useEndTime;

    /** 内容完整性不包含“现在是否过期”：已过期历史快照仍是完整的历史事实。 */
    public String validationError() {
        if (payAmount == null || payAmount <= 0 || voucherValue == null || voucherValue <= 0) return "券金额必须为正整数分";
        if (shopId == null || shopId <= 0 || blank(shopName)) return "券关联店铺信息缺失";
        if (blank(voucherTitle)) return "券名称缺失";
        if (useBeginTime == null || useEndTime == null || !useBeginTime.isBefore(useEndTime)) return "券未配置有效的核销起止时间";
        return null;
    }
    private boolean blank(String value) { return value == null || value.trim().isEmpty(); }
}
