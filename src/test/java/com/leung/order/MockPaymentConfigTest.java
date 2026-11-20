package com.leung.order;

import com.leung.config.MockPaymentConfig;
import com.leung.controller.MockPaymentController;
import com.leung.service.MockPaymentChannel;
import com.leung.service.MockPaymentService;
import com.leung.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 检查实际条件装配：默认不开启，非dev/demo误开即启动失败。 */
class MockPaymentConfigTest {
    private final ApplicationContextRunner runner=new ApplicationContextRunner()
            .withUserConfiguration(MockPaymentConfig.class,MockPaymentController.class,MockPaymentService.class,MockPaymentChannel.class)
            .withBean(VoucherOrderMapper.class,()->mock(VoucherOrderMapper.class))
            .withBean(PaymentRecordMapper.class,()->mock(PaymentRecordMapper.class))
            .withBean(BusinessAuditMapper.class,()->mock(BusinessAuditMapper.class))
            .withBean(TransactionTemplate.class,()->mock(TransactionTemplate.class));
    @Test void defaultAndExplicitFalseDoNotExposeMockBeans() {
        runner.run(ctx->assertThat(ctx).doesNotHaveBean(MockPaymentController.class).doesNotHaveBean(MockPaymentService.class));
        runner.withPropertyValues("spring.profiles.active=dev","leung.payment.mock-enabled=false")
                .run(ctx->assertThat(ctx).doesNotHaveBean(MockPaymentController.class));
    }
    @Test void enablingOutsideDevOrDemoFailsStartup() {
        runner.withPropertyValues("spring.profiles.active=prod","leung.payment.mock-enabled=true")
                .run(ctx->assertThat(ctx).hasFailed());
    }
    @Test void devAndDemoCanEnableAllMockBeans() {
        for(String profile:new String[]{"dev","demo"})
            runner.withPropertyValues("spring.profiles.active="+profile,"leung.payment.mock-enabled=true")
                    .run(ctx->assertThat(ctx).hasNotFailed().hasSingleBean(MockPaymentController.class)
                            .hasSingleBean(MockPaymentService.class).hasSingleBean(MockPaymentChannel.class));
    }
}
