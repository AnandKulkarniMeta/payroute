package com.payroute.intent;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "state_transition")
public class StateTransitionEntity {

    @Id
    private UUID id;

    @Column(name = "intent_id", nullable = false)
    private UUID intentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_state")
    private PaymentState fromState;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_state", nullable = false)
    private PaymentState toState;

    @Column(nullable = false)
    private String cause;

    @Column(nullable = false)
    private String actor;

    @Column(nullable = false)
    private Instant at;

    protected StateTransitionEntity() {
    }

    public StateTransitionEntity(UUID id,
                                 UUID intentId,
                                 PaymentState fromState,
                                 PaymentState toState,
                                 String cause,
                                 String actor,
                                 Instant at) {
        this.id = id;
        this.intentId = intentId;
        this.fromState = fromState;
        this.toState = toState;
        this.cause = cause;
        this.actor = actor;
        this.at = at;
    }

    public UUID getId() {
        return id;
    }

    public UUID getIntentId() {
        return intentId;
    }

    public PaymentState getFromState() {
        return fromState;
    }

    public PaymentState getToState() {
        return toState;
    }

    public String getCause() {
        return cause;
    }

    public String getActor() {
        return actor;
    }

    public Instant getAt() {
        return at;
    }
}
