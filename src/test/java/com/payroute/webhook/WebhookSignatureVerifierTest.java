package com.payroute.webhook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureVerifierTest {

    private static final Instant NOW = Instant.parse("2025-01-15T12:00:00Z");
    private static final String CURRENT_SECRET = "current-secret-for-webhook-tests-minimum-32-bytes";
    private static final String PREVIOUS_SECRET = "previous-secret-for-webhook-tests-minimum-32-bytes";
    private static final String WRONG_SECRET = "wrong-secret-for-webhook-tests-minimum-32-bytes";
    private static final byte[] BODY = "{\"value\":\"café\",\"amount\":100}".getBytes(StandardCharsets.UTF_8);
    private static final Duration TOLERANCE = Duration.ofSeconds(5);

    private final WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(
            Clock.fixed(NOW, ZoneOffset.UTC)
    );

    @Test
    void acceptsValidSignatureForRawUtf8Body() {
        String header = signedHeader(CURRENT_SECRET, Long.toString(NOW.getEpochSecond()), BODY);

        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isTrue();
    }

    @Test
    void acceptsCurrentOrPreviousConfiguredSecret() {
        List<String> secrets = List.of(CURRENT_SECRET, PREVIOUS_SECRET);

        assertThat(verifier.verify(
                BODY,
                signedHeader(CURRENT_SECRET, Long.toString(NOW.getEpochSecond()), BODY),
                secrets,
                TOLERANCE
        )).isTrue();
        assertThat(verifier.verify(
                BODY,
                signedHeader(PREVIOUS_SECRET, Long.toString(NOW.getEpochSecond()), BODY),
                secrets,
                TOLERANCE
        )).isTrue();
    }

    @Test
    void rejectsWrongSecretAndChangedBodyBytes() {
        String header = signedHeader(WRONG_SECRET, Long.toString(NOW.getEpochSecond()), BODY);
        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();

        byte[] changedBody = BODY.clone();
        changedBody[changedBody.length - 1] ^= 1;
        String validHeader = signedHeader(
                CURRENT_SECRET,
                Long.toString(NOW.getEpochSecond()),
                BODY
        );
        assertThat(verifier.verify(changedBody, validHeader, List.of(CURRENT_SECRET), TOLERANCE))
                .isFalse();
    }

    @Test
    void whitespaceChangesInvalidateTheSignature() {
        byte[] changedBody = "{\"value\":\"café\",\"amount\": 100}".getBytes(StandardCharsets.UTF_8);
        String header = signedHeader(CURRENT_SECRET, Long.toString(NOW.getEpochSecond()), BODY);

        assertThat(verifier.verify(changedBody, header, List.of(CURRENT_SECRET), TOLERANCE))
                .isFalse();
    }

    @Test
    void acceptsAnyMatchingV1AmongSeveralValues() {
        String timestamp = Long.toString(NOW.getEpochSecond());
        String validSignature = signatureHex(CURRENT_SECRET, timestamp, BODY);
        String header = "t=" + timestamp + ",v1=" + "0".repeat(64) + ",v1=" + validSignature;

        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isTrue();
    }

    @Test
    void signsTheExactTimestampTextFromTheHeader() {
        String timestamp = "000" + NOW.getEpochSecond();
        String header = signedHeader(CURRENT_SECRET, timestamp, BODY);

        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isTrue();
    }

    @Test
    void rejectsHeaderTimestampChangedWithoutRecomputingSignature() {
        String timestamp = Long.toString(NOW.getEpochSecond());
        String header = signedHeader(CURRENT_SECRET, timestamp, BODY);
        String changedTimestampHeader = header.replace(
                "t=" + timestamp,
                "t=" + (NOW.getEpochSecond() + 1)
        );

        assertThat(verifier.verify(BODY, changedTimestampHeader, List.of(CURRENT_SECRET), TOLERANCE))
                .isFalse();
    }

    @Test
    void rejectsExpiredAndFarFutureTimestamps() {
        String expired = signedHeader(
                CURRENT_SECRET,
                Long.toString(NOW.minusSeconds(6).getEpochSecond()),
                BODY
        );
        String farFuture = signedHeader(
                CURRENT_SECRET,
                Long.toString(NOW.plusSeconds(6).getEpochSecond()),
                BODY
        );

        assertThat(verifier.verify(BODY, expired, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();
        assertThat(verifier.verify(BODY, farFuture, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(longs = {-5, 5})
    void acceptsBothToleranceBoundaries(long secondsFromNow) {
        Instant signedAt = NOW.plusSeconds(secondsFromNow);
        String header = signedHeader(CURRENT_SECRET, Long.toString(signedAt.getEpochSecond()), BODY);

        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(longs = {-6, 6})
    void rejectsOneSecondBeyondEitherToleranceBoundary(long secondsFromNow) {
        Instant signedAt = NOW.plusSeconds(secondsFromNow);
        String header = signedHeader(CURRENT_SECRET, Long.toString(signedAt.getEpochSecond()), BODY);

        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "v1=",
            "t=1736942400",
            "t=,v1=0000000000000000000000000000000000000000000000000000000000000000",
            "t=invalid,v1=0000000000000000000000000000000000000000000000000000000000000000",
            "t=1736942400,t=1736942400,v1=0000000000000000000000000000000000000000000000000000000000000000",
            "t=1736942400,v1=",
            "t=1736942400,v1=xyz",
            "t=1736942400,v1=gggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggggg",
            "t=1736942400,v1=0000000000000000000000000000000000000000000000000000000000000000,",
            "t=1736942400, v1=0000000000000000000000000000000000000000000000000000000000000000",
            "t=999999999999999999999999999999999999,v1=0000000000000000000000000000000000000000000000000000000000000000",
            "unknown=value,t=1736942400,v1=0000000000000000000000000000000000000000000000000000000000000000"
    })
    void rejectsMalformedSignatureHeaders(String header) {
        assertThat(verifier.verify(BODY, header, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();
    }

    @Test
    void rejectsMissingOrInvalidVerificationInputs() {
        assertThat(verifier.verify(BODY, null, List.of(CURRENT_SECRET), TOLERANCE)).isFalse();
        assertThat(verifier.verify(BODY, "t=1,v1=" + "0".repeat(64), List.of(), TOLERANCE))
                .isFalse();
        assertThat(verifier.verify(BODY, "t=1,v1=" + "0".repeat(64), List.of("short"), TOLERANCE))
                .isFalse();
    }

    private static String signedHeader(String secret, String timestamp, byte[] body) {
        return "t=" + timestamp + ",v1=" + signatureHex(secret, timestamp, body);
    }

    private static String signatureHex(String secret, String timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
