package com.leung.config;

import com.leung.utils.TraceId;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * 每请求一个 traceId：调用方带了 X-Trace-Id 就沿用，否则新生成。
 * 写 MDC 供日志使用，同时回写响应头，用户报障时能直接对上服务端那一条。
 *
 * <p>必须 finally 清理：Tomcat 线程复用，不清理会让下一个请求顶着上一个的 traceId。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE) // 要早于拦截器和业务日志
public class TraceIdFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String incoming = request.getHeader(TraceId.HEADER);
        String traceId = (incoming == null || incoming.trim().isEmpty()) ? TraceId.newId() : incoming.trim();

        TraceId.set(traceId);
        response.setHeader(TraceId.HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            TraceId.clear();
        }
    }
}
