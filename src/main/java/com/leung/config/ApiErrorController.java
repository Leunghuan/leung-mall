package com.leung.config;

import com.leung.dto.Result;
import com.leung.utils.TraceId;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.RequestDispatcher;
import javax.servlet.http.HttpServletRequest;

/**
 * 兜住"没进 Controller 就失败"的请求：404、405、容器级异常。
 * 这类错误不走 @RestControllerAdvice，默认返回 {timestamp,status,error,path}，
 * 和业务接口的 Result 结构不一致，前端要写两套解析。
 */
@Slf4j
@RestController
public class ApiErrorController implements ErrorController {

    @RequestMapping("/error")
    public Result error(HttpServletRequest request) {
        Object statusCode = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        Object uri = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        int status = (statusCode instanceof Integer) ? (Integer) statusCode : 500;

        if (status == HttpStatus.NOT_FOUND.value()) {
            return Result.fail("接口不存在：" + uri);
        }
        if (status == HttpStatus.METHOD_NOT_ALLOWED.value()) {
            return Result.fail("请求方法不支持：" + uri);
        }
        log.error("请求处理失败 status={} uri={} traceId={}", status, uri, TraceId.current());
        return Result.fail("服务器异常，请稍后重试（traceId: " + TraceId.current() + "）");
    }

    @Override
    public String getErrorPath() {
        return "/error";
    }
}
