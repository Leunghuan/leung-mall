package com.leung.controller;

import com.leung.auth.RbacAdminService;
import com.leung.auth.RequirePermission;
import com.leung.dto.Result;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.web.bind.annotation.*;

@RestController
@Api(tags = "管理员权限管理")
@RequestMapping("/admin/rbac")
@RequirePermission("admin:manage")
public class AdminRbacController {
    private final RbacAdminService service;

    public AdminRbacController(RbacAdminService service) {
        this.service = service;
    }

    @GetMapping("/users/{id}")
    @ApiOperation("查询用户角色、权限和绑定店铺")
    public Result describe(@PathVariable long id) {
        return Result.ok(service.describe(id));
    }

    @PutMapping("/users/{id}/roles/{role}")
    @ApiOperation("授予用户角色")
    public Result grant(@PathVariable long id, @PathVariable String role) {
        service.changeRole(id, role, true);
        return Result.ok();
    }

    @DeleteMapping("/users/{id}/roles/{role}")
    @ApiOperation("撤销用户角色")
    public Result revoke(@PathVariable long id, @PathVariable String role) {
        service.changeRole(id, role, false);
        return Result.ok();
    }

    @PutMapping("/users/{id}/shops/{shopId}")
    @ApiOperation("绑定商家店铺")
    public Result bind(@PathVariable long id, @PathVariable long shopId) {
        service.bindShop(id, shopId, true);
        return Result.ok();
    }

    @DeleteMapping("/users/{id}/shops/{shopId}")
    @ApiOperation("解除商家店铺绑定")
    public Result unbind(@PathVariable long id, @PathVariable long shopId) {
        service.bindShop(id, shopId, false);
        return Result.ok();
    }

    @PostMapping("/users/{id}/kickout")
    @ApiOperation("使用户全部登录会话失效")
    public Result kickout(@PathVariable long id) {
        service.kickout(id);
        return Result.ok();
    }
}
