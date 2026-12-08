package com.payroute.webhook;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
@ConfigurationProperties(prefix = "payroute.psp.simpsp2.webhook")
public class WebhookSimpsp2Properties {

    private List<String> secrets = new ArrayList<>();
    private Duration tolerance = Duration.ofSeconds(300);
    private int maxBodySize = 65_536;

    @PostConstruct
    public void validate() {
        if (secrets == null || secrets.isEmpty()) {
            throw new IllegalStateException(
                    "payroute.psp.simpsp2.webhook.secrets must contain at least one signing secret"
            );
        }
        for (String secret : secrets) {
            if (secret == null || secret.length() < 32) {
                throw new IllegalStateException(
                        "Each payroute.psp.simpsp2.webhook.secrets entry must be at least 32 characters"
                );
            }
        }
        if (tolerance == null || tolerance.isNegative() || maxBodySize <= 0) {
            throw new IllegalStateException("Invalid simpsp2 webhook tolerance or max-body-size");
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
