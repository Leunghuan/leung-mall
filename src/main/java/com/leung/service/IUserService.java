package com.leung.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.leung.dto.LoginFormDTO;
import com.leung.dto.Result;
import com.leung.entity.User;

import javax.servlet.http.HttpSession;

/**
 * <p>
 *  服务类
 * </p>
 *
 */
public interface IUserService extends IService<User> {

    /**
     * 发送手机验证码
     */
    Result sendCode(String phone);
    /**
     * 登录功能
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    Result login(LoginFormDTO loginForm);
    /**
     * 签到功能
     */
    Result sign();

    Result signCount();
}
