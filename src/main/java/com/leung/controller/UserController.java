package com.leung.controller;


import cn.hutool.core.bean.BeanUtil;
import cn.dev33.satoken.stp.StpUtil;
import com.leung.auth.AnonymousAccess;
import com.leung.auth.RbacRepository;
import com.leung.dto.LoginFormDTO;
import com.leung.dto.Result;
import com.leung.dto.UserDTO;
import com.leung.entity.User;
import com.leung.entity.UserInfo;
import com.leung.service.IUserInfoService;
import com.leung.service.IUserService;
import com.leung.utils.Params;
import com.leung.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 */
@Slf4j
@RestController
@RequestMapping("/user")
public class UserController {

    @Resource
    private IUserService userService;

    @Resource
    private IUserInfoService userInfoService;

    @Resource
    private RbacRepository rbacRepository;

    /**
     * 发送手机验证码
     */
    @PostMapping("code")
    @AnonymousAccess
    public Result sendCode(@RequestParam("phone") String phone) {
        // 格式错就别往下走：发短信有成本，Redis 限流标记还会白占一分钟
        Params.phone(phone);
        log.info("发送手机验证码:{}", phone);
        return userService.sendCode(phone);
    }

    /**
     * 登录功能
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    @PostMapping("/login")
    @AnonymousAccess
    public Result login(@RequestBody LoginFormDTO loginForm){
        Params.notNull(loginForm, "登录参数");
        Params.phone(loginForm.getPhone());
        return userService.login(loginForm);
    }

    /**
     * Sa-Token 会使当前令牌失效，AuthorizationInterceptor 负责清理 UserHolder。
     */
    @PostMapping("/logout")
    public Result logout(@RequestHeader(value = "authorization", required = false) String token){
        if (token == null || token.isEmpty()){
            return Result.fail("未登录");
        }
        StpUtil.logout();
        return Result.ok();
    }

    @GetMapping("/me")
    public Result me(){
        // UserHolder 里只有 id，这里按 id 回查补回完整信息
        UserDTO cached = UserHolder.getUser();
        if (cached == null) {
            return Result.ok();
        }
        User user = userService.getById(cached.getId());
        if (user == null) {
            return Result.ok(cached);
        }
        return Result.ok(BeanUtil.copyProperties(user, UserDTO.class));
    }

    @GetMapping("/permissions")
    public Result permissions() {
        long userId = StpUtil.getLoginIdAsLong();
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("roles", rbacRepository.roles(userId));
        result.put("permissions", rbacRepository.permissions(userId));
        return Result.ok(result);
    }

    @GetMapping("/info/{id}")
    public Result info(@PathVariable("id") Long userId){
        // 查询详情
        UserInfo info = userInfoService.getById(userId);
        if (info == null) {
            // 没有详情，应该是第一次查看详情
            return Result.ok();
        }
        info.setCreateTime(null);
        info.setUpdateTime(null);
        // 返回
        return Result.ok(info);
    }

    // UserController 根据id查询用户

    @GetMapping("/{id}")
    public Result queryUserById(@PathVariable("id") Long userId){
        // 查询详情
        User user = userService.getById(userId);
        if (user == null) {
            return Result.ok();
        }
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        // 返回
        return Result.ok(userDTO);
    }

    @PutMapping("/sign")
    public Result sign(){
        return userService.sign();
    }

    @GetMapping("/sign/count")
    public Result signCount(){
        return userService.signCount();
    }
}
