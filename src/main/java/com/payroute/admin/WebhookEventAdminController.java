package com.payroute.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/v1/admin/webhook-events")
@PreAuthorize("hasAnyRole('OPS', 'ADMIN')")
public class WebhookEventAdminController {

    private static final Set<String> OUTCOMES = Set.of(
            "APPLIED",
            "ALREADY_APPLIED",
            "IGNORED_INFORMATIONAL",
            "UNMATCHED",
            "MISMATCH",
            "CONFLICT"
    );

    private final WebhookEventAdminQueryService queryService;

    public WebhookEventAdminController(WebhookEventAdminQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping
    public ResponseEntity<?> list(
            @RequestParam(name = "outcome", required = false) String outcome,
            @RequestParam(name = "intentId", required = false) UUID intentId,
            @RequestParam(name = "from", required = false) Instant from,
            @RequestParam(name = "to", required = false) Instant to,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size
    ) {
        String normalizedOutcome = outcome == null || outcome.isBlank() ? null : outcome;
        if ((normalizedOutcome != null && !OUTCOMES.contains(normalizedOutcome))
                || page < 0
                || size < 1
                || size > 100
                || (from != null && to != null && from.isAfter(to))) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid_webhook_event_filter"));
        }

        return ResponseEntity.ok(queryService.find(
                normalizedOutcome,
                intentId,
                from,
                to,
                page,
                size
        ));
    }

    public record WebhookEventPage(
            List<WebhookEvent> content,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
    }

    public record WebhookEvent(
            UUID id,
            String psp,
            @JsonProperty("event_id") String eventId,
            @JsonProperty("event_type") String eventType,
            @JsonProperty("processing_outcome") String processingOutcome,
            @JsonProperty("intent_id") UUID intentId,
            @JsonProperty("attempt_id") UUID attemptId,
            @JsonProperty("received_at") Instant receivedAt,
            String details
    ) {
    }
}
