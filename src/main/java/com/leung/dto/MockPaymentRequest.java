package com.leung.dto;

import io.swagger.annotations.ApiModelProperty;
import lombok.Data;

/** 请求只指定订单和幂等键；用户、金额、店铺及支付结果均不能由客户端指定。 */
@Data
public class MockPaymentRequest {
    @ApiModelProperty(value = "本人订单号", required = true)
    private Long orderId;
    @ApiModelProperty(value = "同次请求重试沿用，1~64位ASCII字母数字及._:-，首位字母数字", required = true)
    private String requestKey;
}
