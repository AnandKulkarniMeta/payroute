package com.payroute.webhook;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/v1/webhooks")
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);
    private static final Set<String> EVENT_TYPES = Set.of(
            "authorization.pending",
            "authorization.approved",
            "authorization.declined",
            "capture.pending",
            "capture.captured",
            "capture.declined"
    );
    private static final Set<String> ROOT_FIELDS = Set.of("event_id", "type", "created_at", "data");
    private static final Set<String> DATA_FIELDS = Set.of(
            "idempotency_key", "reference", "authorization_id", "capture_id",
            "amount_minor", "currency", "decline_code"
    );

    private final WebhookSignatureVerifier signatureVerifier;
    private final WebhookPropertiesRegistry propertiesRegistry;
    private final ObjectMapper objectMapper;
    private final WebhookProcessor webhookProcessor;
    private final WebhookMetrics metrics;

    public WebhookController(
            WebhookSignatureVerifier signatureVerifier,
            WebhookPropertiesRegistry propertiesRegistry,
            ObjectMapper objectMapper,
            WebhookProcessor webhookProcessor,
            WebhookMetrics metrics
    ) {
        this.signatureVerifier = signatureVerifier;
        this.propertiesRegistry = propertiesRegistry;
        this.objectMapper = objectMapper;
        this.webhookProcessor = webhookProcessor;
        this.metrics = metrics;
    }

    @PostMapping("/{psp}")
    public ResponseEntity<Map<String, String>> receive(
            @PathVariable String psp,
            @RequestHeader(name = "X-Sim-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody
    ) {
        Optional<WebhookPropertiesRegistry.WebhookConfig> properties = propertiesRegistry.find(psp);
        if (properties.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        Optional<Instant> signatureTimestamp = signatureVerifier.verifyAndGetTimestamp(
                rawBody,
                signature,
                properties.get().secrets(),
                properties.get().tolerance()
        );
        if (signatureTimestamp.isEmpty()) {
            metrics.rejected("signature");
            log.warn("Rejected webhook with invalid signature psp={}", psp);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "invalid_signature"));
        }

        WebhookEventPayload event;
        Instant eventCreatedAt;
        try {
            event = parsePayload(rawBody);
            eventCreatedAt = validatePayload(event);
        } catch (IOException | IllegalArgumentException exception) {
            metrics.rejected("schema");
            return ResponseEntity.badRequest().body(Map.of("error", "invalid_webhook_payload"));
        }

        log.info("Verified webhook signature eventId={} psp={}", event.eventId(), psp);
        String outcome = webhookProcessor.process(
                psp,
                event,
                rawBody,
                signatureTimestamp.get(),
                eventCreatedAt
        );
        metrics.processed(outcome);
        return ResponseEntity.ok(Map.of("outcome", outcome));
    }

    private WebhookEventPayload parsePayload(byte[] rawBody) throws IOException {
        if (rawBody == null) {
            throw new IllegalArgumentException("Webhook body is missing");
        }
        try (JsonParser parser = objectMapper.getFactory().createParser(rawBody)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode root = objectMapper.readTree(parser);
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Webhook body contains trailing JSON content");
            }
            if (root == null || !hasExactFields(root, ROOT_FIELDS)) {
                throw new IllegalArgumentException("Webhook body has an unexpected schema");
            }
            JsonNode data = root.get("data");
            if (data == null || !data.isObject() || !hasExactFields(data, DATA_FIELDS)) {
                throw new IllegalArgumentException("Webhook data has an unexpected schema");
            }
            requireText(root, "event_id");
            requireText(root, "type");
            requireText(root, "created_at");
            requireText(data, "idempotency_key");
            requireText(data, "reference");
            requireText(data, "authorization_id");
            requireNullableText(data, "capture_id");
            requireNullableText(data, "decline_code");
            requireText(data, "currency");
            if (!data.get("amount_minor").isIntegralNumber()) {
                throw new IllegalArgumentException("Webhook amount must be an integer");
            }
            return objectMapper.readerFor(WebhookEventPayload.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(root);
        }
    }

    private boolean hasExactFields(JsonNode node, Set<String> fields) {
        if (!node.isObject() || node.size() != fields.size()) {
            return false;
        }
        for (String field : fields) {
            if (!node.has(field)) {
                return false;
            }
        }
        return true;
    }

    private void requireText(JsonNode node, String field) {
        if (!node.get(field).isTextual()) {
            throw new IllegalArgumentException("Webhook field must be a string: " + field);
        }
    }

    private void requireNullableText(JsonNode node, String field) {
        if (!node.get(field).isNull() && !node.get(field).isTextual()) {
            throw new IllegalArgumentException("Webhook field must be a string or null: " + field);
        }
    }

    private Instant validatePayload(WebhookEventPayload event) {
        if (event.eventId() == null || event.eventId().isBlank()
                || event.type() == null || !EVENT_TYPES.contains(event.type())
                || event.data() == null) {
            throw new IllegalArgumentException("Webhook event fields are invalid");
        }

        WebhookEventPayload.Data data = event.data();
        if (data.idempotencyKey() == null || data.idempotencyKey().isBlank()
                || data.reference() == null || data.reference().isBlank()
                || data.authorizationId() == null || data.authorizationId().isBlank()
                || data.amountMinor() == null || data.amountMinor() <= 0
                || data.currency() == null || !data.currency().matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Webhook payment data is invalid");
        }
        if ("capture.captured".equals(event.type())
                && (data.captureId() == null || data.captureId().isBlank())) {
            throw new IllegalArgumentException("Captured events require a capture id");
        }
        try {
            OffsetDateTime createdAt = OffsetDateTime.parse(event.createdAt());
            if (createdAt.getOffset().getTotalSeconds() != 0) {
                throw new IllegalArgumentException("Webhook event time must be UTC");
            }
            return createdAt.toInstant();
        } catch (DateTimeParseException | NullPointerException exception) {
            throw new IllegalArgumentException("Webhook event time is invalid", exception);
        }
    }
}
