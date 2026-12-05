package com.payroute;

import com.payroute.api.security.Role;
import com.payroute.intent.CaptureFlowHooks;
import com.payroute.intent.CapturePaymentService;
import com.payroute.intent.ConfirmFlowHooks;
import com.payroute.intent.ConfirmPaymentService;
import com.payroute.intent.IntentModels.PaymentIntentView;
import com.payroute.intent.MerchantStatus;
import com.payroute.intent.PaymentAttemptEntity;
import com.payroute.intent.PaymentAttemptRepository;
import com.payroute.intent.PaymentState;
import com.payroute.psp.AuthRequest;
import com.payroute.psp.PspResult;
import com.payroute.psp.SimPspAdapter;
import com.payroute.webhook.WebhookProperties;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(ConfirmPaymentIntegrationTest.HooksConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConfirmPaymentIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final AtomicBoolean THROW_AFTER_ATTEMPT = new AtomicBoolean();
    private static final AtomicBoolean THROW_AFTER_CAPTURE_ATTEMPT = new AtomicBoolean();
    private static final AtomicReference<SettlementGate> CONFIRM_SETTLEMENT_GATE = new AtomicReference<>();
    private static final AtomicReference<SettlementGate> CAPTURE_SETTLEMENT_GATE = new AtomicReference<>();
    private static final GenericContainer<?> SIMULATOR = new GenericContainer<>(
            new ImageFromDockerfile().withFileFromPath(".", Path.of("simulator"))
    )
            .withEnv("SIM_TEST_MODE", "true")
            .withExposedPorts(8000)
            .waitingFor(Wait.forHttp("/health").forPort(8000).withStartupTimeout(Duration.ofMinutes(3)));

    static {
        SIMULATOR.start();
    }

    private List<Integer> parallelCaptures(Fixture fixture, int workers) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < workers; index++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start barrier timed out");
                    }
                    return capture(fixture).getStatusCode().value();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PaymentAttemptRepository attemptRepository;

    @Autowired
    private SimPspAdapter simPspAdapter;

    @Autowired
    private WebhookProperties webhookProperties;

    @Autowired
    private Clock clock;

    @DynamicPropertySource
    static void simulatorProperties(DynamicPropertyRegistry registry) {
        registry.add("psp.simpsp.base-url",
                () -> "http://" + SIMULATOR.getHost() + ":" + SIMULATOR.getMappedPort(8000));
    }

    @BeforeEach
    void resetSimulator() {
        THROW_AFTER_ATTEMPT.set(false);
        THROW_AFTER_CAPTURE_ATTEMPT.set(false);
        CONFIRM_SETTLEMENT_GATE.set(null);
        CAPTURE_SETTLEMENT_GATE.set(null);
        simulatorPost("/sim/reset", null);
        simulatorConfig("approve", 0);
    }

    @Test
    void approveConfirmsOnceAndRecordsAuditTrail() {
        Fixture fixture = fixture(true);
        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("AUTHORISED");
        assertThat(attempts(fixture.intentId())).singleElement().satisfies(attempt -> {
            assertThat(attempt.getAttemptNo()).isEqualTo(1);
            assertThat(attempt.getState()).isEqualTo("SUCCEEDED");
            assertThat(attempt.getPspIdempotencyKey())
                    .isEqualTo("payroute-" + fixture.intentId() + "-auth-1");
            assertThat(attempt.getRequestHash()).hasSize(64);
        });
        PaymentIntentView view = getIntent(fixture);
        assertThat(view.transitions()).extracting(transition -> transition.fromState() + "->" + transition.toState())
                .contains("CREATED->ROUTED", "ROUTED->AUTH_PENDING", "AUTH_PENDING->AUTHORISED");
        assertThat(authorisationsHeld()).isEqualTo(1);
    }

    @Test
    void authorizationWebhookWinsRaceWithConfirmSettlement() throws Exception {
        Fixture fixture = fixture(true);
        SettlementGate gate = new SettlementGate();
        CONFIRM_SETTLEMENT_GATE.set(gate);
        Logger logger = (Logger) LoggerFactory.getLogger(ConfirmPaymentService.class);
        ListAppender<ILoggingEvent> appender = attachAppender(logger);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<ResponseEntity<Map>> confirmation = executor.submit(() -> confirm(fixture));
            assertThat(gate.entered.await(10, TimeUnit.SECONDS)).isTrue();

            PaymentAttemptEntity attempt = attempts(fixture.intentId()).getFirst();
            ResponseEntity<Map> webhook = deliverWebhook(
                    "authorization.approved",
                    attempt.getPspIdempotencyKey(),
                    fixture.intentId().toString(),
                    "race-auth-" + fixture.intentId(),
                    null,
                    null,
                    "evt-race-auth-" + fixture.intentId()
            );
            assertThat(webhook.getStatusCode().value()).isEqualTo(200);
            assertThat(webhook.getBody().get("outcome")).isEqualTo("APPLIED");

            gate.release.countDown();
            ResponseEntity<Map> flowResponse = confirmation.get(20, TimeUnit.SECONDS);
            assertThat(flowResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(flowResponse.getBody().get("state")).isEqualTo("AUTHORISED");
            assertThat(attempts(fixture.intentId())).singleElement().satisfies(updated -> {
                assertThat(updated.getState()).isEqualTo("SUCCEEDED");
                assertThat(updated.getPspRef()).isEqualTo("race-auth-" + fixture.intentId());
            });
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT actor FROM state_transition WHERE intent_id = ? AND to_state = 'AUTHORISED'",
                    String.class,
                    fixture.intentId()
            )).isEqualTo("webhook");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).contains("Confirm settlement lost race to matching state");
            });
            assertThat(appender.list).noneSatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("Confirm result was not committed"));
        } finally {
            gate.release.countDown();
            CONFIRM_SETTLEMENT_GATE.set(null);
            executor.shutdownNow();
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void captureWebhookWinsRaceAndPostsLedgerOnlyOnce() throws Exception {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        captureSimulatorConfig("capture_success", 0);

        SettlementGate gate = new SettlementGate();
        CAPTURE_SETTLEMENT_GATE.set(gate);
        Logger logger = (Logger) LoggerFactory.getLogger(CapturePaymentService.class);
        ListAppender<ILoggingEvent> appender = attachAppender(logger);
        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<ResponseEntity<Map>> captureResponse = executor.submit(() -> capture(fixture));
            assertThat(gate.entered.await(10, TimeUnit.SECONDS)).isTrue();

            List<PaymentAttemptEntity> recordedAttempts = attempts(fixture.intentId());
            PaymentAttemptEntity authorization = recordedAttempts.get(0);
            PaymentAttemptEntity capture = recordedAttempts.get(1);
            ResponseEntity<Map> webhook = deliverWebhook(
                    "capture.captured",
                    capture.getPspIdempotencyKey(),
                    fixture.intentId().toString(),
                    authorization.getPspRef(),
                    "race-capture-" + fixture.intentId(),
                    null,
                    "evt-race-capture-" + fixture.intentId()
            );
            assertThat(webhook.getStatusCode().value()).isEqualTo(200);
            assertThat(webhook.getBody().get("outcome")).isEqualTo("APPLIED");

            gate.release.countDown();
            ResponseEntity<Map> flowResponse = captureResponse.get(20, TimeUnit.SECONDS);
            assertThat(flowResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(flowResponse.getBody().get("state")).isEqualTo("CAPTURED");
            assertThat(attempts(fixture.intentId())).hasSize(2);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                    Long.class,
                    fixture.intentId()
            )).isEqualTo(1L);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT actor FROM state_transition WHERE intent_id = ? AND to_state = 'CAPTURED'",
                    String.class,
                    fixture.intentId()
            )).isEqualTo("webhook");
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.INFO);
                assertThat(event.getFormattedMessage()).contains("Capture settlement lost race to matching state");
            });
            assertThat(appender.list).noneSatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("Capture result was not committed"));
        } finally {
            gate.release.countDown();
            CAPTURE_SETTLEMENT_GATE.set(null);
            executor.shutdownNow();
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void declineIsRecordedAsDefiniteFailure() {
        simulatorConfig("decline", 0);
        Fixture fixture = fixture(true);

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("FAILED");
        assertThat(response.getBody().get("failureCode")).isIn(
                "insufficient_funds", "do_not_honour", "card_expired");
        assertThat(attempts(fixture.intentId())).singleElement()
                .extracting(PaymentAttemptEntity::getState).isEqualTo("DECLINED");
        assertThat(authorisationsHeld()).isZero();
    }

    @Test
    void timeoutAfterSuccessIsUnknownAndARepeatDoesNotCallThePspAgain() {
        simulatorConfig("timeout_after_success", 0);
        Fixture fixture = fixture(true);

        ResponseEntity<Map> first = confirm(fixture);
        int requestsAfterFirst = requestsReceived();
        ResponseEntity<Map> repeated = confirm(fixture);

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody().get("state")).isEqualTo("UNKNOWN");
        assertThat(repeated.getStatusCode().value()).isEqualTo(202);
        assertThat(repeated.getBody().get("state")).isEqualTo("UNKNOWN");
        assertThat(attempts(fixture.intentId())).hasSize(1);
        assertThat(requestsReceived()).isEqualTo(requestsAfterFirst);
        assertThat(authorisationsHeld()).isEqualTo(1);
    }

    @Test
    void timeoutBeforeProcessingIsIndistinguishableFromTimeoutAfterSuccessToTheClient() {
        simulatorConfig("timeout_before_processing", 0);
        Fixture fixture = fixture(true);

        ResponseEntity<Map> response = confirm(fixture);

        // Both timeout scenarios look identical to PayRoute; only simulator ground truth differs.
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getBody().get("state")).isEqualTo("UNKNOWN");
        assertThat(attempts(fixture.intentId())).singleElement()
                .extracting(PaymentAttemptEntity::getState).isEqualTo("UNKNOWN");
        assertThat(authorisationsHeld()).isZero();
    }

    @Test
    void fiveHundredResponsesAreUnknownWhetherOrNotTheSimulatorHeldTheAuthorization() {
        for (String scenario : List.of("5xx_before_processing", "5xx_after_success")) {
            simulatorPost("/sim/reset", null);
            simulatorConfig(scenario, 0);
            Fixture fixture = fixture(true);

            ResponseEntity<Map> response = confirm(fixture);

            assertThat(response.getStatusCode().value()).isEqualTo(202);
            assertThat(response.getBody().get("state")).isEqualTo("UNKNOWN");
            assertThat(attempts(fixture.intentId())).singleElement()
                    .extracting(PaymentAttemptEntity::getState).isEqualTo("UNKNOWN");
            assertThat(authorisationsHeld())
                    .isEqualTo(scenario.equals("5xx_after_success") ? 1 : 0);
        }
    }

    @Test
    void fiftyConcurrentConfirmsOfOneIntentCreateOnlyOneAttempt() throws Exception {
        simulatorConfig("approve", 300);
        Fixture fixture = fixture(true);

        List<Integer> statuses = parallelConfirms(List.of(fixture), 50);

        assertThat(statuses).hasSize(50).allMatch(status -> Set.of(200, 202, 409).contains(status));
        assertThat(attempts(fixture.intentId())).hasSize(1);
        assertThat(authorisationsHeld()).isEqualTo(1);
        assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.AUTHORISED);
    }

    @Test
    void fiftyDifferentIntentsCompleteWithFiveDatabaseConnections() throws Exception {
        simulatorConfig("approve", 300);
        List<Fixture> fixtures = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            fixtures.add(fixture(true));
        }

        List<Integer> statuses = parallelConfirms(fixtures, 50);

        assertThat(statuses).containsOnly(200);
        assertThat(authorisationsHeld()).isEqualTo(50);
        assertThat(fixtures).allSatisfy(fixture ->
                assertThat(attempts(fixture.intentId())).hasSize(1));
    }

    @Test
    void crashAfterAttemptRecordLeavesPendingAttemptAndLaterConfirmDoesNotCallPsp() {
        Fixture fixture = fixture(true);
        THROW_AFTER_ATTEMPT.set(true);

        ResponseEntity<Map> crashed = confirm(fixture);

        assertThat(crashed.getStatusCode().value()).isEqualTo(500);
        assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.AUTH_PENDING);
        assertThat(attempts(fixture.intentId())).singleElement()
                .extracting(PaymentAttemptEntity::getState).isEqualTo("PENDING");
        assertThat(requestsReceived()).isZero();

        THROW_AFTER_ATTEMPT.set(false);
        ResponseEntity<Map> repeated = confirm(fixture);
        assertThat(repeated.getStatusCode().value()).isEqualTo(409);
        assertThat(repeated.getBody().get("errorCode")).isEqualTo("confirm_in_progress");
        assertThat(attempts(fixture.intentId())).hasSize(1);
        assertThat(requestsReceived()).isZero();
    }

    @Test
    void databaseRejectsASecondPendingAuthorizationAttempt() {
        Fixture fixture = fixture(false);
        UUID firstId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO payment_attempt
                    (id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state, request_hash)
                VALUES (?, ?, 1, 'simpsp', ?, 'AUTH', 'PENDING', 'hash-one')
                """,
                firstId, fixture.intentId(), "first-" + UUID.randomUUID()
        );

        assertThatThrownBy(() -> jdbcTemplate.update(
                """
                INSERT INTO payment_attempt
                    (id, intent_id, attempt_no, psp, psp_idempotency_key, operation, state, request_hash)
                VALUES (?, ?, 2, 'simpsp', ?, 'AUTH', 'PENDING', 'hash-two')
                """,
                UUID.randomUUID(), fixture.intentId(), "second-" + UUID.randomUUID()
        )).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void repeatedConfirmAfterEachTerminalStateMakesNoAdditionalPspCall() {
        for (String scenario : List.of("approve", "decline", "timeout_after_success")) {
            simulatorPost("/sim/reset", null);
            simulatorConfig(scenario, 0);
            Fixture fixture = fixture(true);

            ResponseEntity<Map> first = confirm(fixture);
            int calls = requestsReceived();
            ResponseEntity<Map> repeated = confirm(fixture);

            assertThat(repeated.getStatusCode()).isEqualTo(first.getStatusCode());
            assertThat(repeated.getBody().get("state")).isEqualTo(first.getBody().get("state"));
            assertThat(requestsReceived()).isEqualTo(calls);
            assertThat(attempts(fixture.intentId())).hasSize(1);
        }
    }

    @Test
    void noRouteFailsIntentWithoutRecordingOrSendingAnAttempt() {
        Fixture fixture = fixture(false);

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("FAILED");
        assertThat(response.getBody().get("failureCode")).isEqualTo("no_route");
        assertThat(attempts(fixture.intentId())).isEmpty();
        assertThat(requestsReceived()).isZero();
    }

    @Test
    void unregisteredFirstPspIsTreatedAsNoRoute() {
        Fixture fixture = fixture(true);
        ownerJdbcTemplate.update(
                "UPDATE routing_rule SET psp_order = ARRAY['unregistered'] WHERE match->>'merchant_id' = ?",
                fixture.merchantId().toString()
        );

        ResponseEntity<Map> response = confirm(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("FAILED");
        assertThat(response.getBody().get("failureCode")).isEqualTo("no_route");
        assertThat(attempts(fixture.intentId())).isEmpty();
        assertThat(requestsReceived()).isZero();
    }

    @Test
    void confirmEnforcesMerchantScopeRoleAuthenticationAndMerchantStatus() {
        Fixture owner = fixture(true);
        Fixture otherMerchant = fixture(false);

        assertThat(confirm(owner, otherMerchant.apiKey()).getStatusCode().value()).isEqualTo(404);
        assertThat(requestsReceived()).isZero();

        HttpHeaders opsHeaders = new HttpHeaders();
        opsHeaders.setBearerAuth(jwtFor("ops-user", Role.OPS, null));
        ResponseEntity<Map> ops = exchangeConfirm(owner.intentId(), opsHeaders);
        assertThat(ops.getStatusCode().value()).isEqualTo(403);

        ResponseEntity<Map> anonymous = exchangeConfirm(owner.intentId(), new HttpHeaders());
        assertThat(anonymous.getStatusCode().value()).isEqualTo(401);

        for (MerchantStatus inactive : List.of(MerchantStatus.SUSPENDED, MerchantStatus.ARCHIVED)) {
            Fixture inactiveFixture = fixture(true);
            ownerJdbcTemplate.update(
                    "UPDATE merchant SET status = ? WHERE id = ?",
                    inactive.name(),
                    inactiveFixture.merchantId()
            );
            assertThat(confirm(inactiveFixture).getStatusCode().value()).isEqualTo(403);
        }
        assertThat(requestsReceived()).isZero();
    }

    @Test
    void adapterUsesPspIdempotencyAndClassifiesChangedBodyConflictAsDefiniteRejection() {
        String key = "adapter-test-" + UUID.randomUUID();
        AuthRequest request = new AuthRequest("intent-ref", 100, "INR");

        PspResult first = simPspAdapter.authorise(request, key);
        PspResult repeated = simPspAdapter.authorise(request, key);
        PspResult changedBody = simPspAdapter.authorise(new AuthRequest("intent-ref", 101, "INR"), key);

        assertThat(first).isInstanceOf(PspResult.Approved.class);
        assertThat(repeated).isEqualTo(first);
        assertThat(changedBody).isEqualTo(new PspResult.RejectedBeforeSend("http_422"));
        assertThat(authorisationsHeld()).isEqualTo(1);
    }

    @Test
    void successfulCaptureCommitsIntentAttemptAndLedgerTogether() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        captureSimulatorConfig("capture_success", 0);

        ResponseEntity<Map> captured = capture(fixture);
        int requestsAfterCapture = captureRequestsReceived();
        ResponseEntity<Map> repeated = capture(fixture);

        assertThat(captured.getStatusCode().value()).isEqualTo(200);
        assertThat(captured.getBody().get("state")).isEqualTo("CAPTURED");
        assertThat(captured.getBody().get("capturedAttemptId")).isNotNull();
        assertThat(repeated.getStatusCode().value()).isEqualTo(200);
        assertThat(repeated.getBody().get("state")).isEqualTo("CAPTURED");
        assertThat(captureRequestsReceived()).isEqualTo(requestsAfterCapture);
        assertThat(capturesHeld()).isEqualTo(1);

        List<PaymentAttemptEntity> attempts = attempts(fixture.intentId());
        assertThat(attempts).hasSize(2);
        assertThat(attempts).extracting(PaymentAttemptEntity::getOperation)
                .containsExactly("AUTH", "CAPTURE");
        PaymentAttemptEntity captureAttempt = attempts.get(1);
        assertThat(captureAttempt.getAttemptNo()).isEqualTo(1);
        assertThat(captureAttempt.getState()).isEqualTo("CAPTURED");
        assertThat(captureAttempt.getPspRef()).isNotBlank();
        assertThat(captureAttempt.getPspIdempotencyKey())
                .isEqualTo("payroute-" + fixture.intentId() + "-capture-1");
        assertThat(getIntent(fixture).attempts()).extracting(attempt -> attempt.operation())
                .containsExactly("AUTH", "CAPTURE");
        assertThat(getIntent(fixture).transitions())
                .extracting(transition -> transition.fromState() + "->" + transition.toState())
                .contains("AUTHORISED->CAPTURE_PENDING", "CAPTURE_PENDING->CAPTURED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT SUM(posting.debit_minor)
                FROM posting
                JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.intent_id = ?
                """,
                Long.class,
                fixture.intentId()
        )).isEqualTo(1200L);
        assertThat(jdbcTemplate.queryForObject(
                """
                SELECT SUM(posting.credit_minor)
                FROM posting
                JOIN ledger_entry ON ledger_entry.id = posting.entry_id
                WHERE ledger_entry.intent_id = ?
                """,
                Long.class,
                fixture.intentId()
        )).isEqualTo(1200L);
    }

    @Test
    void definiteCaptureDeclineReturnsToAuthorisedAndDoesNotPostLedger() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        captureSimulatorConfig("capture_declined", 0);

        ResponseEntity<Map> response = capture(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().get("state")).isEqualTo("AUTHORISED");
        assertThat(attempts(fixture.intentId())).hasSize(2);
        assertThat(attempts(fixture.intentId()).get(1).getState()).isEqualTo("DECLINED");
        assertThat(getIntent(fixture).transitions()).anySatisfy(transition -> {
            assertThat(transition.fromState()).isEqualTo(PaymentState.CAPTURE_PENDING);
            assertThat(transition.toState()).isEqualTo(PaymentState.AUTHORISED);
            assertThat(transition.cause()).isEqualTo("capture_failed");
            assertThat(transition.actor()).isEqualTo("capture-flow");
        });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                fixture.intentId()
        )).isZero();
        assertThat(capturesHeld()).isZero();
    }

    @Test
    void definiteCaptureFailureCanBeRetriedWithTheNextAttemptKey() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        captureSimulatorConfig("capture_declined", 0);
        assertThat(capture(fixture).getBody().get("state")).isEqualTo("AUTHORISED");

        captureSimulatorConfig("capture_success", 0);
        ResponseEntity<Map> retry = capture(fixture);

        assertThat(retry.getStatusCode().value()).isEqualTo(200);
        assertThat(retry.getBody().get("state")).isEqualTo("CAPTURED");
        assertThat(attempts(fixture.intentId())).extracting(PaymentAttemptEntity::getPspIdempotencyKey)
                .contains("payroute-" + fixture.intentId() + "-capture-1",
                        "payroute-" + fixture.intentId() + "-capture-2");
        assertThat(attempts(fixture.intentId()).get(2).getAttemptNo()).isEqualTo(2);
        assertThat(capturesHeld()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1);
    }

    @Test
    void unknownCaptureOutcomeIsNotRetried() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        captureSimulatorConfig("timeout_after_success", 0);

        ResponseEntity<Map> first = capture(fixture);
        int requestsAfterFirst = captureRequestsReceived();
        ResponseEntity<Map> repeated = capture(fixture);

        assertThat(first.getStatusCode().value()).isEqualTo(202);
        assertThat(first.getBody().get("state")).isEqualTo("UNKNOWN");
        assertThat(repeated.getStatusCode().value()).isEqualTo(202);
        assertThat(repeated.getBody().get("state")).isEqualTo("UNKNOWN");
        assertThat(attempts(fixture.intentId())).hasSize(2);
        assertThat(attempts(fixture.intentId()).get(1).getState()).isEqualTo("UNKNOWN");
        assertThat(captureRequestsReceived()).isEqualTo(requestsAfterFirst);
        assertThat(capturesHeld()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                fixture.intentId()
        )).isZero();
    }

    @Test
    void captureIsRejectedWhenAuthorizationOutcomeIsUnknown() {
        simulatorConfig("timeout_after_success", 0);
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getBody().get("state")).isEqualTo("UNKNOWN");

        ResponseEntity<Map> response = capture(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().get("errorCode")).isEqualTo("invalid_state");
        assertThat(captureRequestsReceived()).isZero();
        assertThat(attempts(fixture.intentId())).hasSize(1);
    }

    @Test
    void ledgerFailureRollsBackCaptureSettlementAndLeavesPendingAttempt() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        jdbcTemplate.update(
                """
                INSERT INTO account (id, code, type, normal_side, currency)
                VALUES (?, ?, 'ASSET', 'DEBIT', 'INR')
                """,
                UUID.randomUUID(),
                "MERCHANT_PAYABLE:" + fixture.merchantId() + ":INR"
        );
        captureSimulatorConfig("capture_success", 0);

        ResponseEntity<Map> response = capture(fixture);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.CAPTURE_PENDING);
        assertThat(attempts(fixture.intentId())).hasSize(2);
        assertThat(attempts(fixture.intentId()).get(1).getState()).isEqualTo("PENDING");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ?",
                Long.class,
                fixture.intentId()
        )).isZero();
        assertThat(capturesHeld()).isEqualTo(1);
    }

    @Test
    void crashAfterCaptureAttemptRecordDoesNotCallPspOrStartAnotherCapture() {
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);
        THROW_AFTER_CAPTURE_ATTEMPT.set(true);

        ResponseEntity<Map> crashed = capture(fixture);

        assertThat(crashed.getStatusCode().value()).isEqualTo(500);
        assertThat(getIntent(fixture).state()).isEqualTo(PaymentState.CAPTURE_PENDING);
        assertThat(attempts(fixture.intentId())).hasSize(2);
        assertThat(attempts(fixture.intentId()).get(1).getState()).isEqualTo("PENDING");
        assertThat(captureRequestsReceived()).isZero();

        THROW_AFTER_CAPTURE_ATTEMPT.set(false);
        ResponseEntity<Map> repeated = capture(fixture);
        assertThat(repeated.getStatusCode().value()).isEqualTo(409);
        assertThat(repeated.getBody().get("errorCode")).isEqualTo("capture_in_progress");
        assertThat(captureRequestsReceived()).isZero();
    }

    @Test
    void concurrentCapturesSendOnlyOnePspRequest() throws Exception {
        simulatorConfig("approve", 0);
        captureSimulatorConfig("capture_success", 300);
        Fixture fixture = fixture(true);
        assertThat(confirm(fixture).getStatusCode().value()).isEqualTo(200);

        List<Integer> statuses = parallelCaptures(fixture, 25);

        assertThat(statuses).hasSize(25).allMatch(status -> Set.of(200, 202, 409).contains(status));
        assertThat(statuses).contains(200);
        assertThat(attempts(fixture.intentId())).hasSize(2);
        assertThat(captureRequestsReceived()).isEqualTo(1);
        assertThat(capturesHeld()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entry WHERE intent_id = ? AND entry_type = 'CAPTURE'",
                Long.class,
                fixture.intentId()
        )).isEqualTo(1);
    }

    @Test
    void captureEnforcesMerchantScopeRoleAuthenticationAndMerchantStatus() {
        Fixture owner = fixture(true);
        Fixture otherMerchant = fixture(false);
        assertThat(confirm(owner).getStatusCode().value()).isEqualTo(200);

        assertThat(capture(owner, otherMerchant.apiKey()).getStatusCode().value()).isEqualTo(404);
        assertThat(captureRequestsReceived()).isZero();

        HttpHeaders opsHeaders = new HttpHeaders();
        opsHeaders.setBearerAuth(jwtFor("ops-user", Role.OPS, null));
        assertThat(exchangeCapture(owner.intentId(), opsHeaders).getStatusCode().value()).isEqualTo(403);
        assertThat(exchangeCapture(owner.intentId(), new HttpHeaders()).getStatusCode().value()).isEqualTo(401);

        Fixture inactive = fixture(true);
        assertThat(confirm(inactive).getStatusCode().value()).isEqualTo(200);
        ownerJdbcTemplate.update(
                "UPDATE merchant SET status = 'SUSPENDED' WHERE id = ?",
                inactive.merchantId()
        );
        assertThat(capture(inactive).getStatusCode().value()).isEqualTo(403);
        assertThat(captureRequestsReceived()).isZero();
    }

    private Fixture fixture(boolean addRoutingRule) {
        String apiKey = "phase2-key-" + UUID.randomUUID();
        UUID merchantId = seedMerchant("Phase 2 Merchant", apiKey, MerchantStatus.ACTIVE);
        if (addRoutingRule) {
            String criteria = """
                    {"currency":"INR","min_amount_minor":1000,"max_amount_minor":5000,
                     "merchant_id":"%s","payment_method":"UPI","bank_code":"HDFC"}
                    """.formatted(merchantId);
            ownerJdbcTemplate.update(
                    "INSERT INTO routing_rule (id, priority, match, psp_order, active) "
                            + "VALUES (?, 100, ?::jsonb, ARRAY['simpsp'], TRUE)",
                    UUID.randomUUID(),
                    criteria
            );
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        headers.set("Idempotency-Key", "order-" + UUID.randomUUID());
        ResponseEntity<PaymentIntentView> created = rest.exchange(
                "/v1/payment-intents",
                HttpMethod.POST,
                new HttpEntity<>(
                        "{\"amountMinor\":1200,\"currency\":\"INR\",\"paymentMethod\":\"UPI\",\"bankCode\":\"HDFC\"}",
                        headers
                ),
                PaymentIntentView.class
        );
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        return new Fixture(apiKey, merchantId, created.getBody().id());
    }

    private ResponseEntity<Map> confirm(Fixture fixture) {
        return confirm(fixture, fixture.apiKey());
    }

    private ResponseEntity<Map> confirm(Fixture fixture, String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", apiKey);
        return exchangeConfirm(fixture.intentId(), headers);
    }

    private ResponseEntity<Map> exchangeConfirm(UUID intentId, HttpHeaders headers) {
        return rest.exchange(
                "/v1/payment-intents/" + intentId + "/confirm",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
    }

    private ResponseEntity<Map> capture(Fixture fixture) {
        return capture(fixture, fixture.apiKey());
    }

    private ResponseEntity<Map> capture(Fixture fixture, String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", apiKey);
        return exchangeCapture(fixture.intentId(), headers);
    }

    private ResponseEntity<Map> exchangeCapture(UUID intentId, HttpHeaders headers) {
        return rest.exchange(
                "/v1/payment-intents/" + intentId + "/capture",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
    }

    private ResponseEntity<Map> deliverWebhook(
            String type,
            String idempotencyKey,
            String reference,
            String authorizationId,
            String captureId,
            String declineCode,
            String eventId
    ) throws Exception {
        String captureJson = captureId == null ? "null" : "\"" + captureId + "\"";
        String declineJson = declineCode == null ? "null" : "\"" + declineCode + "\"";
        byte[] body = """
                {"event_id":"%s","type":"%s","created_at":"%s","data":{"idempotency_key":"%s","reference":"%s","authorization_id":"%s","capture_id":%s,"amount_minor":1200,"currency":"INR","decline_code":%s}}
                """.formatted(
                eventId,
                type,
                clock.instant(),
                idempotencyKey,
                reference,
                authorizationId,
                captureJson,
                declineJson
        ).trim().getBytes(StandardCharsets.UTF_8);
        long timestamp = clock.instant().getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(
                webhookProperties.getSecrets().get(0).getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"
        ));
        mac.update(Long.toString(timestamp).getBytes(StandardCharsets.US_ASCII));
        mac.update((byte) '.');
        mac.update(body);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Sim-Signature",
                "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal()));
        return rest.exchange(
                "/v1/webhooks/simpsp",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                Map.class
        );
    }

    private ListAppender<ILoggingEvent> attachAppender(Logger logger) {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void waitAtSettlementGate(AtomicReference<SettlementGate> gateReference) {
        SettlementGate gate = gateReference.get();
        if (gate == null) {
            return;
        }
        gate.entered.countDown();
        try {
            if (!gate.release.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Settlement test gate timed out");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Settlement test gate was interrupted", exception);
        }
    }

    private PaymentIntentView getIntent(Fixture fixture) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", fixture.apiKey());
        return rest.exchange(
                "/v1/payment-intents/" + fixture.intentId(),
                HttpMethod.GET,
                new HttpEntity<>(headers),
                PaymentIntentView.class
        ).getBody();
    }

    private List<PaymentAttemptEntity> attempts(UUID intentId) {
        return attemptRepository.findByIntentIdOrderByStartedAtAsc(intentId);
    }

    private List<Integer> parallelConfirms(List<Fixture> fixtures, int workers) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int index = 0; index < workers; index++) {
                Fixture fixture = fixtures.size() == 1 ? fixtures.getFirst() : fixtures.get(index);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start barrier timed out");
                    }
                    return confirm(fixture).getStatusCode().value();
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private void simulatorConfig(String scenario, int fixedLatencyMs) {
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) simulatorGet("/sim/config");
        values.put("forced_scenario", scenario);
        values.put("fixed_latency_ms", fixedLatencyMs);
        values.put("timeout_delay_ms", 3000);
        simulatorPost("/sim/config", values);
    }

    private void captureSimulatorConfig(String scenario, int fixedLatencyMs) {
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) simulatorGet("/sim/config");
        values.put("forced_capture_scenario", scenario);
        values.put("fixed_latency_ms", fixedLatencyMs);
        values.put("timeout_delay_ms", 0);
        simulatorPost("/sim/config", values);
    }

    private Object simulatorGet(String path) {
        return simulatorClient().getForObject(simulatorUrl(path), Object.class);
    }

    private Object simulatorPost(String path, Object body) {
        return simulatorClient().postForObject(simulatorUrl(path), body, Object.class);
    }

    private Map<String, Object> simulatorStats() {
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) simulatorGet("/sim/stats");
        return values;
    }

    private int authorisationsHeld() {
        return ((Number) simulatorStats().get("authorisations_held")).intValue();
    }

    private int requestsReceived() {
        return ((Number) simulatorStats().get("requests_received")).intValue();
    }

    private int capturesHeld() {
        return ((Number) simulatorStats().get("captures_held")).intValue();
    }

    private int captureRequestsReceived() {
        return ((Number) simulatorStats().get("capture_requests_received")).intValue();
    }

    private org.springframework.web.client.RestTemplate simulatorClient() {
        return new org.springframework.web.client.RestTemplate();
    }

    private String simulatorUrl(String path) {
        return "http://" + SIMULATOR.getHost() + ":" + SIMULATOR.getMappedPort(8000) + path;
    }

    record Fixture(String apiKey, UUID merchantId, UUID intentId) {
    }

    private static final class SettlementGate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class HooksConfiguration {
        @Bean
        @Primary
        ConfirmFlowHooks crashingHook() {
            return new ConfirmFlowHooks() {
                @Override
                public void afterAttemptRecorded(UUID intentId, UUID attemptId) {
                    if (THROW_AFTER_ATTEMPT.get()) {
                        throw new IllegalStateException("simulated crash after attempt recording");
                    }
                }

                @Override
                public void beforeSettlement() {
                    waitAtSettlementGate(CONFIRM_SETTLEMENT_GATE);
                }
            };
        }

        @Bean
        @Primary
        CaptureFlowHooks crashingCaptureHook() {
            return new CaptureFlowHooks() {
                @Override
                public void afterAttemptRecorded(UUID intentId, UUID attemptId) {
                    if (THROW_AFTER_CAPTURE_ATTEMPT.get()) {
                        throw new IllegalStateException("simulated crash after capture attempt recording");
                    }
                }

                @Override
                public void beforeSettlement() {
                    waitAtSettlementGate(CAPTURE_SETTLEMENT_GATE);
                }
            };
        }
    }
}
