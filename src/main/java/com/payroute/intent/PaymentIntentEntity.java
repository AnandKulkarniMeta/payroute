package com.payroute.intent;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_intent")
public class PaymentIntentEntity {

    @Id
    private UUID id;

    @Column(name = "merchant_id", nullable = false)
    private UUID merchantId;

    @Column(name = "idempotency_key", nullable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", nullable = false)
    private String requestHash;

    @Column(name = "amount_minor", nullable = false)
    private long amountMinor;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "payment_method", nullable = false)
    private String paymentMethod;

    @Column(name = "bank_code")
    private String bankCode;

    @Column(name = "failure_code")
    private String failureCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false)
    private PaymentState state;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "captured_attempt_id")
    private UUID capturedAttemptId;

    @Column(name = "refunded_amount_minor", nullable = false)
    private long refundedAmountMinor;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentIntentEntity() {
    }

    public PaymentIntentEntity(UUID id,
                               UUID merchantId,
                               String idempotencyKey,
                               String requestHash,
                               long amountMinor,
                               String currency,
                               String paymentMethod,
                               String bankCode,
                               PaymentState state,
                               Instant now) {
        this.id = id;
        this.merchantId = merchantId;
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.amountMinor = amountMinor;
        this.currency = currency;
        this.paymentMethod = paymentMethod;
        this.bankCode = bankCode;
        this.state = state;
        this.refundedAmountMinor = 0L;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getMerchantId() {
        return merchantId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public long getAmountMinor() {
        return amountMinor;
    }

    public String getCurrency() {
        return currency;
    }

    public String getPaymentMethod() {
        return paymentMethod;
    }

    public String getBankCode() {
        return bankCode;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public PaymentState getState() {
        return state;
    }

    public long getVersion() {
        return version;
    }

    public UUID getCapturedAttemptId() {
        return capturedAttemptId;
    }

    public long getRefundedAmountMinor() {
        return refundedAmountMinor;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    void applyValidatedTransition(PaymentState targetState, Instant now) {
        this.state = targetState;
        this.updatedAt = now;
    }
}
