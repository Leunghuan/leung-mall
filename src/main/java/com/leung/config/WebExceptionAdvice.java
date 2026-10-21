package com.leung.config;

import com.leung.dto.Result;
import com.leung.utils.TraceId;
import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.exception.NotRoleException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.BindingResult;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

/**
 * 全局异常出口。两条原则：
 * ① 只对真故障记 error，参数写错记 warn —— 否则真故障会被淹在日志里；
 * ② 对外只给一句话 + traceId，堆栈、SQL 一律不外泄。
 */
@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    @ExceptionHandler(NotLoginException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public Result handleNotLogin(NotLoginException e) {
        return Result.fail("请先登录或重新登录");
    }

    @ExceptionHandler({NotPermissionException.class, NotRoleException.class})
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public Result handleForbidden(Exception e) {
        return Result.fail("无权访问该资源");
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Result> handleStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatus()).body(Result.fail(e.getStatus().getReasonPhrase()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    @ResponseStatus(HttpStatus.PAYLOAD_TOO_LARGE)
    public Result handleLargeUpload(MaxUploadSizeExceededException e) {
        return Result.fail("上传文件超过大小限制");
    }

    @ExceptionHandler(BusinessException.class)
    public Result handleBusiness(BusinessException e) {
        log.warn("业务校验未通过：{}", e.getMessage());
        return Result.fail(e.getMessage());
    }

    /** @Valid 校验失败：把每个字段的错误拼成一句话，前端不用自己遍历 */
    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class})
    public Result handleBind(Exception e) {
        BindingResult result = (e instanceof MethodArgumentNotValidException)
                ? ((MethodArgumentNotValidException) e).getBindingResult()
                : ((BindException) e).getBindingResult();

        String message = result.getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .collect(Collectors.joining("；"));

        log.warn("参数校验失败：{}", message);
        return Result.fail("参数错误：" + (message.isEmpty() ? "请求参数不合法" : message));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result handleMissingParam(MissingServletRequestParameterException e) {
        return Result.fail("缺少参数：" + e.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return Result.fail("参数类型错误：" + e.getName());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result handleUnreadable(HttpMessageNotReadableException e) {
        return Result.fail("请求体格式错误，应为合法 JSON");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public Result handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return Result.fail("请求方法不支持：" + e.getMethod());
    }

    /** 兜底：到这里就是真故障，完整堆栈进日志 */
    @ExceptionHandler(Exception.class)
    public Result handleException(Exception e) {
        String traceId = TraceId.current();
        log.error("未预期异常 traceId={}", traceId, e);
        return Result.fail("服务器异常，请稍后重试（traceId: " + traceId + "）");
    }
}
