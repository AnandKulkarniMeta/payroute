package com.payroute.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.payroute.intent.PaymentIntentEntity;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.Comparator;

@Component
public class PaymentRouter {

    private final RoutingRuleRepository ruleRepository;

    public PaymentRouter(RoutingRuleRepository ruleRepository) {
        this.ruleRepository = ruleRepository;
    }

    public Optional<String> route(PaymentIntentEntity intent) {
        return routeCandidates(intent).stream().findFirst();
    }

    public List<String> routeCandidates(PaymentIntentEntity intent) {
        List<RoutingRuleEntity> rules = ruleRepository.findByActiveTrueOrderByPriorityAscIdAsc();
        return rules.stream()
                .filter(RoutingRuleEntity::isActive)
                .sorted(Comparator.comparingInt(RoutingRuleEntity::getPriority)
                        .thenComparing(RoutingRuleEntity::getId))
                .filter(rule -> matches(rule.getMatchCriteria(), intent))
                .findFirst()
                .map(rule -> List.copyOf(java.util.Arrays.asList(rule.getPspOrder())))
                .orElseGet(List::of);
    }

    private boolean matches(JsonNode criteria, PaymentIntentEntity intent) {
        if (criteria == null || !criteria.isObject()) {
            throw new IllegalStateException("Routing rule match criteria must be a JSON object");
        }
        return matchesText(criteria, "currency", intent.getCurrency())
                && matchesNumber(criteria, "min_amount_minor", intent.getAmountMinor(), true)
                && matchesNumber(criteria, "max_amount_minor", intent.getAmountMinor(), false)
                && matchesUuid(criteria, "merchant_id", intent.getMerchantId())
                && matchesText(criteria, "payment_method", intent.getPaymentMethod())
                && matchesNullableText(criteria, "bank_code", intent.getBankCode());
    }

    private boolean matchesText(JsonNode criteria, String field, String actual) {
        JsonNode expected = criteria.get(field);
        if (expected == null || expected.isNull()) {
            return true;
        }
        if (!expected.isTextual()) {
            throw invalidCriterion(field);
        }
        return expected.textValue().equalsIgnoreCase(actual);
    }

    private boolean matchesNullableText(JsonNode criteria, String field, String actual) {
        JsonNode expected = criteria.get(field);
        if (expected == null || expected.isNull()) {
            return true;
        }
        return actual != null && matchesText(criteria, field, actual);
    }

    private boolean matchesNumber(JsonNode criteria, String field, long amount, boolean minimum) {
        JsonNode bound = criteria.get(field);
        if (bound == null || bound.isNull()) {
            return true;
        }
        if (!bound.isIntegralNumber() || !bound.canConvertToLong()) {
            throw invalidCriterion(field);
        }
        return minimum ? amount >= bound.longValue() : amount <= bound.longValue();
    }

    private boolean matchesUuid(JsonNode criteria, String field, UUID actual) {
        JsonNode expected = criteria.get(field);
        if (expected == null || expected.isNull()) {
            return true;
        }
        if (!expected.isTextual()) {
            throw invalidCriterion(field);
        }
        try {
            return UUID.fromString(expected.textValue()).equals(actual);
        } catch (IllegalArgumentException ex) {
            throw invalidCriterion(field);
        }
    }

    private IllegalStateException invalidCriterion(String field) {
        return new IllegalStateException("Invalid routing rule criterion: " + field);
    }
}
