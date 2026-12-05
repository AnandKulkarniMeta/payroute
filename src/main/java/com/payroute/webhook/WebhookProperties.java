package com.payroute.webhook;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "payroute.psp.simpsp.webhook")
public class WebhookProperties {

    private List<String> secrets = new ArrayList<>();
    private Duration tolerance = Duration.ofSeconds(300);
    private int maxBodySize = 65_536;

    @PostConstruct
    public void validate() {
        if (secrets == null || secrets.isEmpty()) {
            throw new IllegalStateException(
                    "payroute.psp.simpsp.webhook.secrets must contain at least one signing secret"
            );
        }
        for (int index = 0; index < secrets.size(); index++) {
            String secret = secrets.get(index);
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException(
                        "Each payroute.psp.simpsp.webhook.secrets entry must be at least 32 characters"
                );
            }
        }
        if (tolerance == null || tolerance.isNegative()) {
            throw new IllegalStateException("payroute.psp.simpsp.webhook.tolerance must not be negative");
        }
        if (maxBodySize <= 0) {
            throw new IllegalStateException("payroute.psp.simpsp.webhook.max-body-size must be positive");
        }
    }

    public List<String> getSecrets() {
        return secrets;
    }

    public void setSecrets(List<String> secrets) {
        this.secrets = secrets;
    }

    public Duration getTolerance() {
        return tolerance;
    }

    public void setTolerance(Duration tolerance) {
        this.tolerance = tolerance;
    }

    public int getMaxBodySize() {
        return maxBodySize;
    }

    public void setMaxBodySize(int maxBodySize) {
        this.maxBodySize = maxBodySize;
    }
}
