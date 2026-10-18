package com.leung.utils;

import cn.hutool.core.util.StrUtil;
import com.leung.config.BusinessException;

/**
 * 入参断言，失败抛 {@link BusinessException}，由全局异常处理转成统一 Result。
 *
 * <p>不用 @Valid：离线仓库没有 hibernate-validator，没有校验器实现时 @Valid 不报错也不生效，
 * 那比不校验更危险。补上 spring-boot-starter-validation 后可逐个替换，调用点就是迁移清单。
 */
public final class Params {

    private Params() {
    }

    public static <T> T notNull(T value, String name) {
        if (value == null) {
            throw new BusinessException(name + " 不能为空");
        }
        return value;
    }

    public static String notBlank(String value, String name) {
        if (StrUtil.isBlank(value)) {
            throw new BusinessException(name + " 不能为空");
        }
        return value;
    }

    public static String phone(String phone) {
        if (StrUtil.isBlank(phone)) {
            throw new BusinessException("手机号不能为空");
        }
        if (RegexUtils.isPhoneInvalid(phone)) {
            throw new BusinessException("手机号格式不正确");
        }
        return phone;
    }

    public static long positive(Long value, String name) {
        if (value == null) {
            throw new BusinessException(name + " 不能为空");
        }
        if (value <= 0) {
            throw new BusinessException(name + " 必须为正数");
        }
        return value;
    }

    public static String length(String value, String name, int min, int max) {
        if (value == null) {
            throw new BusinessException(name + " 不能为空");
        }
        int len = value.length();
        if (len < min || len > max) {
            throw new BusinessException(name + " 长度必须为 " + min + "~" + max + " 个字符，当前 " + len);
        }
        return value;
    }

    public static void isTrue(boolean condition, String message) {
        if (!condition) {
            throw new BusinessException(message);
        }
    }
}
