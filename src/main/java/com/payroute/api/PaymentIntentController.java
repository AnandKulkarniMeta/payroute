package com.payroute.api;

import com.payroute.api.security.PayRoutePrincipal;
import com.payroute.common.BadRequestException;
import com.payroute.intent.CaptureIntentResult;
import com.payroute.intent.CapturePaymentService;
import com.payroute.intent.ConfirmPaymentService;
import com.payroute.intent.IntentModels.CreateIntentCommand;
import com.payroute.intent.IntentModels.CreateIntentResult;
import com.payroute.intent.IntentModels.ConfirmIntentResult;
import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.PaymentIntentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;
import java.util.UUID;

@RestController
@RequestMapping("/v1/payment-intents")
@Tag(name = "Payment Intents", description = "Create, authorize, capture, and inspect payment intents")
public class PaymentIntentController {

    private final PaymentIntentService paymentIntentService;
    private final ConfirmPaymentService confirmPaymentService;
    private final CapturePaymentService capturePaymentService;

    public PaymentIntentController(PaymentIntentService paymentIntentService,
                                   ConfirmPaymentService confirmPaymentService,
                                   CapturePaymentService capturePaymentService) {
        this.paymentIntentService = paymentIntentService;
        this.confirmPaymentService = confirmPaymentService;
        this.capturePaymentService = capturePaymentService;
    }

    public record CreatePaymentIntentRequest(
            @NotNull(message = "amountMinor is required")
            @Min(value = 1, message = "amountMinor must be positive minor units")
            Long amountMinor,

            @NotBlank(message = "currency is required")
            @Pattern(regexp = "^[A-Za-z]{3}$", message = "currency must be a 3-letter ISO code")
            String currency,

            @NotBlank(message = "paymentMethod is required")
            @Size(max = 32, message = "paymentMethod must be <= 32 chars")
            String paymentMethod,

            @Size(max = 32, message = "bankCode must be <= 32 chars")
            String bankCode
    ) {
        CreateIntentCommand toCommand() {
            String normalizedBank = (bankCode == null || bankCode.isBlank())
                    ? null
                    : bankCode.trim().toUpperCase(Locale.ROOT);
            return new CreateIntentCommand(
                    amountMinor,
                    currency.trim().toUpperCase(Locale.ROOT),
                    paymentMethod.trim().toUpperCase(Locale.ROOT),
                    normalizedBank
            );
        }
    }

    @PostMapping
    @PreAuthorize("hasRole('MERCHANT')")
    @Operation(
            summary = "Create payment intent idempotently",
            responses = {
                    @ApiResponse(responseCode = "201", description = "Payment intent created or replayed"),
                    @ApiResponse(responseCode = "400", description = "Missing header or validation error",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class))),
                    @ApiResponse(responseCode = "422", description = "Idempotency-Key reused with different payload",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class)))
            }
    )
    public ResponseEntity<PaymentIntentView> createIntent(
            @Parameter(description = "Client-generated idempotency key", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreatePaymentIntentRequest request,
            @AuthenticationPrincipal PayRoutePrincipal principal) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BadRequestException("missing_idempotency_key", "Idempotency-Key header is required");
        }
        CreateIntentResult result = paymentIntentService.createIntent(
                principal.merchantId(),
                idempotencyKey.trim(),
                request.toCommand(),
                principal.actor()
        );
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('MERCHANT', 'OPS', 'FINANCE', 'ADMIN')")
    @Operation(
            summary = "Fetch payment intent state and full transition history",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Payment intent found"),
                    @ApiResponse(responseCode = "404", description = "Payment intent not found",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class)))
            }
    )
    public ResponseEntity<PaymentIntentView> getIntent(
            @PathVariable UUID id,
            @AuthenticationPrincipal PayRoutePrincipal principal) {
        UUID merchantScope = principal.isMerchant() ? principal.merchantId() : null;
        return ResponseEntity.ok(paymentIntentService.getIntent(id, merchantScope));
    }

    @PostMapping("/{id}/confirm")
    @PreAuthorize("hasRole('MERCHANT')")
    @Operation(
            summary = "Confirm a payment intent",
            description = "Synchronously requests authorization. The default 5-second confirm deadline is a "
                    + "merchant-side design budget; clients should set their own timeout above it. "
                    + "An UNKNOWN result is returned as 202 and must not be retried by creating another intent.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Authorization is definite: AUTHORISED or FAILED"),
                    @ApiResponse(responseCode = "202", description = "Authorization outcome is UNKNOWN"),
                    @ApiResponse(responseCode = "409", description = "Confirmation is in progress or state is invalid",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class))),
                    @ApiResponse(responseCode = "404", description = "Intent is not owned by this merchant",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class)))
            }
    )
    public ResponseEntity<PaymentIntentView> confirmIntent(
            @PathVariable UUID id,
            @AuthenticationPrincipal PayRoutePrincipal principal) {
        ConfirmIntentResult result = confirmPaymentService.confirm(id, principal.merchantId());
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }

    @PostMapping("/{id}/capture")
    @PreAuthorize("hasRole('MERCHANT')")
    @Operation(
            summary = "Capture the full amount of an authorised payment",
            description = "Capture is sent to the same PSP that authorised the payment. An UNKNOWN result "
                    + "returns 202 and must not be retried until its outcome is resolved.",
            responses = {
                    @ApiResponse(responseCode = "200", description = "Capture is definite or already completed"),
                    @ApiResponse(responseCode = "202", description = "Capture outcome is UNKNOWN"),
                    @ApiResponse(responseCode = "409", description = "Capture is in progress or state is invalid",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class))),
                    @ApiResponse(responseCode = "404", description = "Intent is not owned by this merchant",
                            content = @Content(schema = @Schema(implementation = ProblemDetail.class)))
            }
    )
    public ResponseEntity<PaymentIntentView> captureIntent(
            @PathVariable UUID id,
            @AuthenticationPrincipal PayRoutePrincipal principal) {
        CaptureIntentResult result = capturePaymentService.capture(id, principal.merchantId());
        return ResponseEntity.status(result.httpStatus()).body(result.body());
    }
}
