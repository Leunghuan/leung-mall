package com.leung.auth;

import java.lang.annotation.*;

/** 只有显式标记的读取和登录接口允许匿名访问。 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AnonymousAccess {
}
