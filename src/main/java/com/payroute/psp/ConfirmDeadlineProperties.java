package com.payroute.psp;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "payroute.confirm")
public class ConfirmDeadlineProperties {

    private Duration deadline = Duration.ofSeconds(5);

    public Duration getDeadline() {
        return deadline;
    }

    public void setDeadline(Duration deadline) {
        this.deadline = deadline;
    }
}
