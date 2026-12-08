package com.payroute.psp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class PspTimeoutConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(PspTimeoutConfiguration.class);

    @Test
    void acceptsDefaultTimeoutBudget() {
        contextRunner.run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void acceptsTestProfileTimeoutBudget() {
        contextRunner
                .withPropertyValues(
                        "psp.simpsp.connect-timeout=500ms",
                        "psp.simpsp.read-timeout=1s",
                        "psp.simpsp2.connect-timeout=500ms",
                        "psp.simpsp2.read-timeout=1s",
                        "payroute.confirm.deadline=2s"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void rejectsBudgetOverDeadlineByOneMillisecondWithPropertyValues() {
        contextRunner
                .withPropertyValues(
                        "psp.simpsp.connect-timeout=1s",
                        "psp.simpsp.read-timeout=3s",
                        "payroute.confirm.deadline=4499ms"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("psp.simpsp.connect-timeout=PT1S")
                            .hasMessageContaining("psp.simpsp.read-timeout=PT3S")
                            .hasMessageContaining("payroute.confirm.deadline=PT4.499S");
                });
    }

    @Test
    void acceptsBudgetExactlyAtDeadlineBoundary() {
        contextRunner
                .withPropertyValues(
                        "psp.simpsp.connect-timeout=1s",
                        "psp.simpsp.read-timeout=3s",
                        "payroute.confirm.deadline=4500ms"
                )
                .run(context -> assertThat(context).hasNotFailed());
    }
}
