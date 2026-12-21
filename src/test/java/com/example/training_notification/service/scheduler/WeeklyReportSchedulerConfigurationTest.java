package com.example.training_notification.service.scheduler;

import com.example.training_notification.factory.NotificationFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class WeeklyReportSchedulerConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(WeeklyReportScheduler.class)
            .withBean(NotificationFactory.class, () -> mock(NotificationFactory.class));

    @Test
    void syntheticWeeklyReportsAreDisabledByDefault() {
        contextRunner.run(context -> assertThat(context)
                .doesNotHaveBean(WeeklyReportScheduler.class));
    }

    @Test
    void syntheticWeeklyReportsRequireExplicitOptIn() {
        contextRunner
                .withPropertyValues("weekly.report.demo-mode.enabled=true")
                .run(context -> assertThat(context)
                        .hasSingleBean(WeeklyReportScheduler.class));
    }
}