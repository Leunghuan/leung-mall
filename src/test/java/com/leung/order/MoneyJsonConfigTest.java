package com.leung.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leung.entity.Voucher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import static org.junit.jupiter.api.Assertions.*;

/** 读取正式YAML验证Boot的真实整数反序列化配置，避免服务层拿到已被截断的小数金额。 */
class MoneyJsonConfigTest {
    @Test void actualYamlRejectsFractionalCentsAndAcceptsIntegerCents() throws Exception {
        org.springframework.core.env.PropertySource<?> source = new YamlPropertySourceLoader()
                .load("actual-application", new ClassPathResource("application.yaml")).get(0);
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources().addFirst(source)).run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    ObjectMapper mapper = ctx.getBean(ObjectMapper.class);
                    assertEquals(Long.valueOf(9000), mapper.readValue("{\"payValue\":9000}", Voucher.class).getPayValue());
                    assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                            () -> mapper.readValue("{\"payValue\":1.5}", Voucher.class));
                    assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
                            () -> mapper.readValue("{\"shopId\":1.5}", Voucher.class));
                });
    }
}
