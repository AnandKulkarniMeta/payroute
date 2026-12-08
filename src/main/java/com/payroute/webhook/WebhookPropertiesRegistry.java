package com.payroute.webhook;

import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class WebhookPropertiesRegistry {

    private final WebhookProperties simpsp;
    private final WebhookSimpsp2Properties simpsp2;

    public WebhookPropertiesRegistry(
            WebhookProperties simpsp,
            WebhookSimpsp2Properties simpsp2
    ) {
        this.simpsp = simpsp;
        this.simpsp2 = simpsp2;
    }

    public Optional<WebhookConfig> find(String psp) {
        if ("simpsp".equals(psp)) {
            return Optional.of(new WebhookConfig(
                    simpsp.getSecrets(), simpsp.getTolerance(), simpsp.getMaxBodySize()
            ));
        }
        if ("simpsp2".equals(psp)) {
            return Optional.of(new WebhookConfig(
                    simpsp2.getSecrets(), simpsp2.getTolerance(), simpsp2.getMaxBodySize()
            ));
        }
        return Optional.empty();
    }

    public record WebhookConfig(java.util.List<String> secrets, java.time.Duration tolerance, int maxBodySize) {
    }
}
