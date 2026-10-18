package com.leung.config;

import com.leung.utils.LoginInterceptor;
import com.leung.utils.RefreshTokenInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;


@Configuration
public class MvcConfig implements WebMvcConfigurer {
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    private static final String[] EXCLUDE_PATHS = {
            "/shop/**",
            "/voucher/**",
            "/shop-type/**",
            "/upload/**",
            "/blog/hot",
            "/user/code",
            "/user/login",
            // 容器把 404/405 转发到 /error，再拦一次就变成 401；actuator 不能被登录拦住
            "/error",
            "/actuator/**",
            // 接口文档：/doc.html 及其元数据接口都不需要登录
            "/doc.html",
            "/webjars/**",
            "/swagger-resources/**",
            "/v2/api-docs",
            "/v3/api-docs/**",
            "/favicon.ico",
            // 运维接口（死信重投），用 X-Admin-Token 自己鉴权，不走登录拦截器
            "/admin/**"
    };
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        //注册拦截器
        registry.addInterceptor(new LoginInterceptor()).excludePathPatterns(EXCLUDE_PATHS).order(1);
        registry.addInterceptor(new RefreshTokenInterceptor(stringRedisTemplate)).addPathPatterns("/**").order(0);
    }
}
