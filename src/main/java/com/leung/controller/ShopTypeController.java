package com.leung.controller;
import com.leung.auth.AnonymousAccess;


import com.leung.dto.Result;
import com.leung.service.IShopTypeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 */
@RestController
@RequestMapping("/shop-type")
public class ShopTypeController {
    @Resource
    private IShopTypeService typeService;

    @GetMapping("list")
    @AnonymousAccess
    public Result queryTypeList() {
        //缓存逻辑统一放在 service.get() 里，这里不要再查一次数据库（原来那次查询结果被直接丢弃了）
        return typeService.get();
    }
}
