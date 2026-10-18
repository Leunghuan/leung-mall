package com.leung.utils;

import com.leung.dto.UserDTO;
import org.springframework.lang.Nullable;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.DispatcherType;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;


public class LoginInterceptor implements HandlerInterceptor {
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // ERROR 分发（404/405 转发到 /error）会再走一遍拦截器链，必须放行，
        // 否则 404 变成"401 空响应"。按 DispatcherType 判断：此时 requestURI 仍是原始路径，按路径排除拦不住。
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            return true;
        }
        UserDTO user = UserHolder.getUser();
        if (user==null){
            // 只 setStatus 不写 body，前端拿到的是"401 + 空响应"，和 Result 结构对不上
            response.setStatus(401);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"success\":false,\"errorMsg\":\"请先登录\"}");
            return false;
        }
        return HandlerInterceptor.super.preHandle(request, response, handler);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable Exception ex) throws Exception {
        HandlerInterceptor.super.afterCompletion(request, response, handler, ex);
    }
}
