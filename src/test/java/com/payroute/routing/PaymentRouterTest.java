package com.payroute.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payroute.intent.PaymentIntentEntity;
import com.payroute.intent.PaymentState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PaymentRouterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final RoutingRuleRepository repository = mock(RoutingRuleRepository.class);
    private final PaymentRouter router = new PaymentRouter(repository);
    private final UUID merchantId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    @Test
    void selectsFirstMatchingRuleInRepositoryPriorityAndIdOrder() throws Exception {
        RoutingRuleEntity priority = rule("00000000-0000-0000-0000-000000000003", 10, "{}", "first");
        RoutingRuleEntity tieFirst = rule("00000000-0000-0000-0000-000000000001", 20, "{}", "tie-first");
        RoutingRuleEntity tieSecond = rule("00000000-0000-0000-0000-000000000002", 20, "{}", "tie-second");
        RoutingRuleEntity inactive = new RoutingRuleEntity(
                UUID.fromString("00000000-0000-0000-0000-000000000000"),
                1,
                MAPPER.readTree("{}"),
                new String[]{"inactive"},
                false
        );
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc())
                .thenReturn(List.of(tieSecond, inactive, tieFirst, priority));

        assertThat(router.route(intent(100, "INR", "UPI", "HDFC"))).contains("first");
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc()).thenReturn(List.of(tieSecond, tieFirst));
        assertThat(router.route(intent(100, "INR", "UPI", "HDFC"))).contains("tie-first");
    }

    @Test
    void returnsOrderedCandidatesFromTheFirstMatchingRule() throws Exception {
        RoutingRuleEntity first = rule(
                "00000000-0000-0000-0000-000000000001",
                1,
                "{}",
                "simpsp",
                "simpsp2"
        );
        RoutingRuleEntity later = rule(
                "00000000-0000-0000-0000-000000000002",
                2,
                "{}",
                "ignored"
        );
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc()).thenReturn(List.of(first, later));

        assertThat(router.routeCandidates(intent(100, "INR", "UPI", "HDFC")))
                .containsExactly("simpsp", "simpsp2");
    }

    @Test
    void appliesInclusiveBoundsAndOptionalMerchantMethodBankCriteria() throws Exception {
        RoutingRuleEntity specific = rule(
                "00000000-0000-0000-0000-000000000001",
                1,
                """
                {"currency":"INR","min_amount_minor":100,"max_amount_minor":200,
                 "merchant_id":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                 "payment_method":"UPI","bank_code":"HDFC"}
                """,
                "specific"
        );
        RoutingRuleEntity fallback = rule("00000000-0000-0000-0000-000000000002", 2, "{}", "fallback");
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc()).thenReturn(List.of(specific, fallback));

        assertThat(router.route(intent(100, "INR", "UPI", "HDFC"))).contains("specific");
        assertThat(router.route(intent(200, "INR", "UPI", "HDFC"))).contains("specific");
        assertThat(router.route(intent(99, "INR", "UPI", "HDFC"))).contains("fallback");
        assertThat(router.route(intent(100, "USD", "UPI", "HDFC"))).contains("fallback");
        assertThat(router.route(intent(100, "INR", "CARD", "HDFC"))).contains("fallback");
        assertThat(router.route(intent(100, "INR", "UPI", "ICICI"))).contains("fallback");
    }

    @Test
    void supportsNullBoundsAndDoesNotMatchAnotherMerchantsRule() throws Exception {
        RoutingRuleEntity merchantRule = rule(
                "00000000-0000-0000-0000-000000000001",
                1,
                """
                {"currency":"INR","min_amount_minor":100,"max_amount_minor":null,
                 "merchant_id":"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"}
                """,
                "merchant-route"
        );
        RoutingRuleEntity fallback = rule("00000000-0000-0000-0000-000000000002", 2, "{}", "fallback");
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc()).thenReturn(List.of(merchantRule, fallback));

        assertThat(router.route(intent(100, "INR", "UPI", null))).contains("merchant-route");
        assertThat(router.route(intent(Long.MAX_VALUE, "INR", "UPI", null))).contains("merchant-route");
        assertThat(router.route(intent(99, "INR", "UPI", null))).contains("fallback");
        assertThat(router.route(intent(100, "INR", "UPI", null, UUID.randomUUID()))).contains("fallback");
    }

    @Test
    void returnsEmptyWhenNoRuleMatches() throws Exception {
        when(repository.findByActiveTrueOrderByPriorityAscIdAsc())
                .thenReturn(List.of(rule("00000000-0000-0000-0000-000000000001", 1, "{\"currency\":\"USD\"}", "simpsp")));
        assertThat(router.route(intent(100, "INR", "UPI", null))).isEmpty();
    }

    private RoutingRuleEntity rule(String id, int priority, String criteria, String psp) throws Exception {
        return new RoutingRuleEntity(
                UUID.fromString(id),
                priority,
                MAPPER.readTree(criteria),
                new String[]{psp},
                true
        );
    }

    private RoutingRuleEntity rule(
            String id,
            int priority,
            String criteria,
            String firstPsp,
            String secondPsp
    ) throws Exception {
        return new RoutingRuleEntity(
                UUID.fromString(id),
                priority,
                MAPPER.readTree(criteria),
                new String[]{firstPsp, secondPsp},
                true
        );
    }

    private PaymentIntentEntity intent(long amount, String currency, String method, String bank) {
        return intent(amount, currency, method, bank, merchantId);
    }

    private PaymentIntentEntity intent(long amount, String currency, String method, String bank, UUID intentMerchantId) {
        return new PaymentIntentEntity(
                UUID.randomUUID(), intentMerchantId, "key", "hash", amount, currency, method, bank,
                PaymentState.CREATED, Instant.now()
        );
    }
}
