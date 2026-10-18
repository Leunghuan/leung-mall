package com.leung.config;

/** 业务可预期失败（参数不合法、状态不允许、资源不存在）：只回提示，不记 error、不打堆栈。 */
public class BusinessException extends RuntimeException {

    public BusinessException(String message) {
        super(message);
    }

    public BusinessException(String message, Throwable cause) {
        super(message, cause);
    }
}
