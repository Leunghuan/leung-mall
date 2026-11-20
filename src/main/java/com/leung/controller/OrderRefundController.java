package com.leung.controller;
import com.leung.auth.RequirePermission;
import com.leung.dto.*;
import com.leung.service.RefundService;
import com.leung.utils.UserHolder;
import io.swagger.annotations.*;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@Api(tags="全额模拟退款")
@ConditionalOnProperty(name="leung.payment.mock-enabled",havingValue="true")
public class OrderRefundController {
    private final RefundService service;
    @PostMapping("/voucher-order/{id}/refund")
    @ApiOperation("本人未核销订单申请全额退款，返回受理状态，不代表已经到账")
    public Result request(@PathVariable Long id,@RequestBody RefundRequest request) {
        return Result.ok(service.request(UserHolder.getUser().getId(),id,request));
    }
    @GetMapping("/voucher-order/{id}/refund")
    @ApiOperation("查询本人的最新退款结果")
    public Result query(@PathVariable Long id) { return Result.ok(service.query(UserHolder.getUser().getId(),id)); }
    @PostMapping("/admin/refunds/{refundNo}/retry")
    @RequirePermission("admin:manage")
    @ApiOperation("管理员同号恢复REVIEW模拟退款，记录审计，不生成第二笔退款")
    public Result retry(@PathVariable String refundNo) { return Result.ok(service.resume(refundNo,UserHolder.getUser().getId())); }
}
