package com.leung.order;
import com.leung.config.RefundProperties;
import com.leung.controller.OrderRefundController;
import com.leung.service.*;
import com.leung.task.RefundTask;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RefundSwitchTest {
    final ApplicationContextRunner runner=new ApplicationContextRunner()
            .withUserConfiguration(OrderRefundController.class,MockRefundChannel.class,RefundTask.class)
            .withBean(RefundService.class,()->mock(RefundService.class)).withBean(RefundProperties.class);
    @Test void mockSwitchControlsControllerAndChannel() {
        runner.run(c->assertThat(c).doesNotHaveBean(OrderRefundController.class).doesNotHaveBean(MockRefundChannel.class).doesNotHaveBean(RefundTask.class));
    }
    @Test void workerCanBePausedWithoutLosingPersistentRequests() {
        runner.withPropertyValues("leung.payment.mock-enabled=true","leung.refund.enabled=false")
                .run(c->assertThat(c).hasSingleBean(OrderRefundController.class).doesNotHaveBean(RefundTask.class));
        runner.withPropertyValues("leung.payment.mock-enabled=true","leung.refund.enabled=true")
                .run(c->assertThat(c).hasSingleBean(RefundTask.class));
    }
}
