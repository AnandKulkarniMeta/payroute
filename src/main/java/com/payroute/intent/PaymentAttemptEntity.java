package com.payroute.intent;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "payment_attempt")
public class PaymentAttemptEntity {

    @Id
    private UUID id;

    @Column(name = "intent_id", nullable = false)
    private UUID intentId;

    @Column(name = "attempt_no", nullable = false)
    private int attemptNo;

    @Column(nullable = false)
    private String psp;

    @Column(name = "psp_idempotency_key", nullable = false, unique = true)
    private String pspIdempotencyKey;

    @Column(name = "psp_ref")
    private String pspRef;

    @Column(nullable = false)
    private String operation;

    @Column(nullable = false)
    private String state;

    @Column(name = "request_hash", nullable = false)
    private String requestHash;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column
    private String outcome;

    @Column(name = "error_code")
    private String errorCode;

    @Column(name = "resolution_count", nullable = false)
    private int resolutionCount;

    @Column(name = "next_resolution_at")
    private Instant nextResolutionAt;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Column(name = "last_resolution_at")
    private Instant lastResolutionAt;

    protected PaymentAttemptEntity() {
    }

    public PaymentAttemptEntity(UUID id,
                                UUID intentId,
                                int attemptNo,
                                String psp,
                                String pspIdempotencyKey,
                                String operation,
                                String state,
                                String requestHash,
                                Instant startedAt) {
        this.id = id;
        this.intentId = intentId;
        this.attemptNo = attemptNo;
        this.psp = psp;
        this.pspIdempotencyKey = pspIdempotencyKey;
        this.operation = operation;
        this.state = state;
        this.requestHash = requestHash;
        this.startedAt = startedAt;
    }

    public UUID getId() {
        return id;
    }

    public UUID getIntentId() {
        return intentId;
    }

    public int getAttemptNo() {
        return attemptNo;
    }

    public String getPsp() {
        return psp;
    }

    public String getPspIdempotencyKey() {
        return pspIdempotencyKey;
    }

    public String getPspRef() {
        return pspRef;
    }

    public String getOperation() {
        return operation;
    }

    public String getState() {
        return state;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public String getOutcome() {
        return outcome;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public int getResolutionCount() {
        return resolutionCount;
    }

    public Instant getNextResolutionAt() {
        return nextResolutionAt;
    }

    public Instant getLeaseUntil() {
        return leaseUntil;
    }

    public Instant getLastResolutionAt() {
        return lastResolutionAt;
    }

    void complete(String state, String pspRef, String errorCode, String outcome, Instant finishedAt) {
        this.state = state;
        this.pspRef = pspRef;
        this.errorCode = errorCode;
        this.outcome = outcome;
        this.finishedAt = finishedAt;
    }
}
