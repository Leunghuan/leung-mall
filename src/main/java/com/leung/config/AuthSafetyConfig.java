package com.leung.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/** 防止仅供开发环境使用的认证辅助功能被意外暴露。 */
@Component
public class AuthSafetyConfig {
    public AuthSafetyConfig(Environment environment,
                            @Value("${leung.auth.log-verification-code:false}") boolean logCodes,
                            @Value("${leung.auth.public-docs:false}") boolean publicDocs) {
        if ((logCodes || publicDocs) && !environment.acceptsProfiles(Profiles.of("dev", "demo"))) {
            throw new IllegalStateException("验证码日志及公开接口文档只能在 dev/demo 环境启用");
        }
    }
}
