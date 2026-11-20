package com.leung.controller;
import com.leung.auth.RequirePermission;
import com.leung.dto.Result;
import com.leung.service.MerchantRedeemService;
import io.swagger.annotations.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/merchant/orders")
@Api(tags="商家订单核销")
@RequiredArgsConstructor
public class MerchantOrderController {
    private final MerchantRedeemService service;
    @PostMapping("/{id}/redeem")
    @RequirePermission("voucher:redeem")
    @ApiOperation("核销绑定店铺的已支付订单，重复调用返回原核销结果")
    public Result redeem(@PathVariable Long id) { return Result.ok(service.redeem(id)); }
}
