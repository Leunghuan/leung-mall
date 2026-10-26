package com.leung.controller;


import com.leung.dto.Result;
import com.leung.service.IVoucherOrderService;
import com.leung.utils.Params;
import com.leung.utils.UserHolder;
import com.leung.service.OrderResultService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 */
@RestController
@Api(tags = "秒杀订单与结果查询")
@RequestMapping("/voucher-order")
public class VoucherOrderController {
    @Resource
    private IVoucherOrderService voucherOrderService;
    @Resource
    private OrderResultService orderResultService;
    @PostMapping("seckill/{id}")
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        // 非法入参不进业务层，避免拿 0/负数去查库、拼 Redis key
        return voucherOrderService.seckillVoucher(Params.positive(voucherId, "券 id"));
    }

    @GetMapping("/{id}")
    @ApiOperation("查询本人的建单处理结果与订单状态")
    public Result result(@PathVariable("id") Long orderId) {
        return Result.ok(orderResultService.find(Params.positive(orderId, "订单 id"), UserHolder.getUser().getId()));
    }
}
