package com.leung.controller;

import com.leung.dto.MockPaymentRequest;
import com.leung.dto.Result;
import com.leung.service.MockPaymentService;
import com.leung.utils.UserHolder;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

/** 无匿名注解，沿用Sa-Token默认登录校验；不接收客户端传来的用户ID或金额。 */
@RestController
@RequestMapping("/payments")
@Api(tags = "本地模拟支付（仅dev/demo）")
@ConditionalOnProperty(name = "leung.payment.mock-enabled", havingValue = "true")
@RequiredArgsConstructor
public class MockPaymentController {
    private final MockPaymentService payments;

    @PostMapping("/mock")
    @ApiOperation("支付本人未超时订单，同次请求重试沿用requestKey")
    public Result pay(@RequestBody MockPaymentRequest request) {
        return Result.ok(payments.pay(UserHolder.getUser().getId(), request));
    }
}
