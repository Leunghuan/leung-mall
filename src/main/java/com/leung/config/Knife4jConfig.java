package com.leung.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import springfox.documentation.builders.ApiInfoBuilder;
import springfox.documentation.builders.PathSelectors;
import springfox.documentation.builders.RequestHandlerSelectors;
import springfox.documentation.service.ApiInfo;
import springfox.documentation.service.ApiKey;
import springfox.documentation.service.AuthorizationScope;
import springfox.documentation.service.SecurityReference;
import springfox.documentation.spi.DocumentationType;
import springfox.documentation.spi.service.contexts.SecurityContext;
import springfox.documentation.spring.web.plugins.Docket;
import springfox.documentation.swagger2.annotations.EnableSwagger2;

import java.util.Collections;

/**
 * 接口文档（knife4j 3.0.2 + springfox 3.0.0，UI 在 /doc.html）。
 *
 * <p>只扫 controller 包；/admin 下的运维接口不进文档 —— 它们要 X-Admin-Token，
 * 出现在文档里会让人以为能直接调。
 */
@Configuration
@EnableSwagger2
public class Knife4jConfig {

    @Bean
    public Docket docket() {
        return new Docket(DocumentationType.SWAGGER_2)
                .groupName("leung-mall")
                .apiInfo(apiInfo())
                .select()
                .apis(RequestHandlerSelectors.basePackage("com.leung.controller"))
                .paths(PathSelectors.regex("^(?!/admin).*"))
                .build()
                // 全局 authorization 头：在 /doc.html 右上角填一次 token，所有接口都带上
                .securitySchemes(Collections.singletonList(new ApiKey("token", "authorization", "header")))
                .securityContexts(Collections.singletonList(SecurityContext.builder()
                        .securityReferences(Collections.singletonList(new SecurityReference("token",
                                new AuthorizationScope[]{new AuthorizationScope("global", "全部接口")})))
                        .build()));
    }

    private ApiInfo apiInfo() {
        return new ApiInfoBuilder()
                .title("leung-mall 接口文档")
                .description("本地生活服务后端：商户/点评/关注流 + 秒杀下单")
                .version("v2")
                .build();
    }
}
