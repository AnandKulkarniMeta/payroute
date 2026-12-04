package com.payroute.routing;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.UUID;

@Entity
@Table(name = "routing_rule")
public class RoutingRuleEntity {

    @Id
    private UUID id;

    @Column(nullable = false)
    private int priority;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "match", nullable = false, columnDefinition = "jsonb")
    private JsonNode matchCriteria;

    @Column(name = "psp_order", nullable = false, columnDefinition = "text[]")
    private String[] pspOrder;

    @Column(nullable = false)
    private boolean active;

    protected RoutingRuleEntity() {
    }

    public RoutingRuleEntity(UUID id, int priority, JsonNode matchCriteria, String[] pspOrder, boolean active) {
        this.id = id;
        this.priority = priority;
        this.matchCriteria = matchCriteria;
        this.pspOrder = pspOrder;
        this.active = active;
    }

    public UUID getId() {
        return id;
    }

    public int getPriority() {
        return priority;
    }

    public JsonNode getMatchCriteria() {
        return matchCriteria;
    }

    public String[] getPspOrder() {
        return pspOrder;
    }

    public boolean isActive() {
        return active;
    }
}
