package com.leung.auth;

import cn.dev33.satoken.stp.StpUtil;
import com.leung.dto.UserDTO;
import com.leung.utils.UserHolder;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.DispatcherType;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/** 默认拒绝匿名访问，只有显式标记的方法才允许公开访问。 */
public class AuthorizationInterceptor implements HandlerInterceptor {
    private final boolean publicDocs;

    public AuthorizationInterceptor(boolean publicDocs) {
        this.publicDocs = publicDocs;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // preHandle 失败时不会单独触发 afterCompletion，因此进入前和失败时都要清理线程变量。
        UserHolder.removeUser();
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            return true;
        }
        try {
            String path = request.getRequestURI().substring(request.getContextPath().length());
            if ("GET".equals(request.getMethod()) && ("/actuator/health".equals(path)
                    || publicDocs && ("/doc.html".equals(path) || path.startsWith("/webjars/")
                    || path.startsWith("/swagger-resources") || "/v2/api-docs".equals(path)
                    || path.startsWith("/v3/api-docs")))) {
                return true;
            }
            Object loginId = StpUtil.getLoginIdDefaultNull();
            if (loginId != null) {
                // 公开读取接口也算活跃请求，但已经过期的令牌不会被重新续期。
                StpUtil.updateLastActiveToNow();
                UserDTO user = new UserDTO();
                user.setId(Long.valueOf(loginId.toString()));
                UserHolder.saveUser(user);
            }
            if (path.startsWith("/actuator/") || !(handler instanceof HandlerMethod)
                    || !((HandlerMethod) handler).getBeanType().getName().startsWith("com.leung.")) {
                StpUtil.checkLogin();
                StpUtil.checkPermission("admin:manage");
                return true;
            }
            HandlerMethod method = (HandlerMethod) handler;
            RequirePermission permission = AnnotatedElementUtils.findMergedAnnotation(
                    method.getMethod(), RequirePermission.class);
            if (permission == null) {
                permission = AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequirePermission.class);
            }
            boolean anonymous = method.hasMethodAnnotation(AnonymousAccess.class);
            if (!anonymous || permission != null) {
                StpUtil.checkLogin();
            }
            if (permission != null) {
                StpUtil.checkPermission(permission.value());
            }
            return true;
        } catch (RuntimeException e) {
            UserHolder.removeUser();
            throw e;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserHolder.removeUser();
    }
}
