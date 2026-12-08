package com.payroute.psp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class PspOutcomeClassifierTest {

    private final PspOutcomeClassifier classifier = new PspOutcomeClassifier(new ObjectMapper());
    private final Logger classifierLogger = (Logger) LoggerFactory.getLogger(PspOutcomeClassifier.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();

    @BeforeEach
    void captureClassifierLogs() {
        logAppender.start();
        classifierLogger.addAppender(logAppender);
    }

    @AfterEach
    void clearInterruptFlag() {
        classifierLogger.detachAppender(logAppender);
        logAppender.stop();
        Thread.interrupted();
    }

    @Test
    void classifiesWellFormedAuthorizationResponses() {
        assertThat(classifier.classifyAuthorizationResponse(200, bytes(
                "{\"id\":\"psp-1\",\"status\":\"approved\",\"decline_code\":null}"
        ))).isEqualTo(new PspResult.Approved("psp-1"));

        assertThat(classifier.classifyAuthorizationResponse(200, bytes(
                "{\"id\":\"psp-2\",\"status\":\"declined\",\"decline_code\":\"do_not_honour\"}"
        ))).isEqualTo(new PspResult.Declined("do_not_honour"));
    }

    @Test
    void malformedSuccessBodiesAreUnknown() {
        for (String body : new String[]{
                "",
                "{}",
                "{\"id\":\"x\",\"status\":\"pending\",\"decline_code\":null}",
                "{\"id\":\"x\",\"status\":\"approved\"}",
                "{\"id\":\"x\",\"status\":\"declined\",\"decline_code\":null}",
                "not-json"
        }) {
            assertThat(classifier.classifyAuthorizationResponse(200, bytes(body)))
                    .as("body=%s", body)
                    .isEqualTo(new PspResult.Unknown("malformed_response"));
        }
    }

    @Test
    void classifiesEveryHttpStatusFamily() {
        assertThat(classifier.classifyAuthorizationResponse(400, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_400"));
        assertThat(classifier.classifyAuthorizationResponse(422, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_422"));
        assertThat(classifier.classifyAuthorizationResponse(401, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyAuthorizationResponse(403, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyAuthorizationResponse(409, new byte[0]))
                .isEqualTo(new PspResult.Unknown("idempotency_conflict"));
        assertThat(classifier.classifyAuthorizationResponse(429, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_429"));
        for (int status : new int[]{500, 502, 503, 599}) {
            assertThat(classifier.classifyAuthorizationResponse(status, new byte[0]))
                    .isEqualTo(new PspResult.Unknown("http_5xx"));
        }
        for (int status : new int[]{100, 199, 300, 302, 404, 499}) {
            assertThat(classifier.classifyAuthorizationResponse(status, new byte[0]))
                    .as("status=%s", status)
                    .isEqualTo(new PspResult.Unknown("unexpected_http_status"));
        }
    }

    @Test
    void classifiesTransportFailuresAndChecksConnectTimeoutBeforeReadTimeout() {
        assertThat(classifier.classifyAuthorizationException(new ConnectException()))
                .isEqualTo(new PspResult.RejectedBeforeSend("connection_refused"));
        assertThat(classifier.classifyAuthorizationException(new UnknownHostException()))
                .isEqualTo(new PspResult.RejectedBeforeSend("unknown_host"));

        HttpConnectTimeoutException connectTimeout = new HttpConnectTimeoutException("connect");
        assertThat(connectTimeout).isInstanceOf(HttpTimeoutException.class);
        assertThat(classifier.classifyAuthorizationException(connectTimeout))
                .isEqualTo(new PspResult.RejectedBeforeSend("connect_timeout"));

        assertThat(classifier.classifyAuthorizationException(new SSLHandshakeException("handshake")))
                .isEqualTo(new PspResult.RejectedBeforeSend("ssl_handshake_failed"));
        assertThat(classifier.classifyAuthorizationException(
                new IOException("wrapped", new SSLHandshakeException("handshake"))))
                .isEqualTo(new PspResult.RejectedBeforeSend("ssl_handshake_failed"));
        assertThat(classifier.classifyAuthorizationException(new HttpTimeoutException("read")))
                .isEqualTo(new PspResult.Unknown("read_timeout"));
        assertThat(classifier.classifyAuthorizationException(new IOException("reset")))
                .isEqualTo(new PspResult.Unknown("io_error"));
        assertThat(classifier.classifyAuthorizationException(new IllegalStateException("other")))
                .isEqualTo(new PspResult.Unknown("unexpected_error"));

        assertThat(classifier.classifyAuthorizationException(new InterruptedException()))
                .isEqualTo(new PspResult.Unknown("interrupted"));
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    @Test
    void classifiesWellFormedCaptureResponses() {
        assertThat(classifier.classifyCaptureResponse(200, bytes(
                "{\"id\":\"capture-1\",\"authorization_id\":\"auth-1\","
                        + "\"status\":\"captured\",\"decline_code\":null}"
        ))).isEqualTo(new CaptureResult.Captured("capture-1"));
        assertThat(classifier.classifyCaptureResponse(200, bytes(
                "{\"id\":\"capture-2\",\"authorization_id\":\"auth-1\","
                        + "\"status\":\"declined\",\"decline_code\":\"capture_not_allowed\"}"
        ))).isEqualTo(new CaptureResult.Declined("capture_not_allowed"));
    }

    @Test
    void malformedCaptureSuccessBodiesAreUnknown() {
        for (String body : new String[]{
                "",
                "{}",
                "{\"id\":\"x\",\"status\":\"captured\",\"decline_code\":null}",
                "{\"id\":\"x\",\"authorization_id\":\"a\",\"status\":\"pending\",\"decline_code\":null}",
                "{\"id\":\"x\",\"authorization_id\":\"a\",\"status\":\"captured\"}",
                "{\"id\":\"x\",\"authorization_id\":\"a\",\"status\":\"declined\",\"decline_code\":null}",
                "not-json"
        }) {
            assertThat(classifier.classifyCaptureResponse(200, bytes(body)))
                    .as("body=%s", body)
                    .isEqualTo(new CaptureResult.Unknown("malformed_response"));
        }
    }

    @Test
    void classifiesStatusEnquiriesOnlyForStructuredNotFoundAndFinalResults() {
        assertThat(classifier.classifyEnquiryResponse(
                404, bytes("{\"code\":\"not_found\"}"), true
        )).isEqualTo(new PspEnquiryResult.NotFound());
        assertThat(classifier.classifyEnquiryResponse(
                404, bytes("{\"detail\":\"Not Found\"}"), true
        )).isEqualTo(new PspEnquiryResult.Unavailable("unstructured_not_found_response"));
        assertThat(classifier.classifyEnquiryResponse(
                404, bytes("not-json"), true
        )).isEqualTo(new PspEnquiryResult.Unavailable("malformed_not_found_response"));
        assertThat(classifier.classifyEnquiryResponse(
                503, new byte[0], true
        )).isEqualTo(new PspEnquiryResult.Unavailable("http_503"));
        assertThat(classifier.classifyEnquiryResponse(
                200, bytes("{\"id\":\"auth-1\",\"status\":\"approved\",\"decline_code\":null}"), true
        )).isEqualTo(new PspEnquiryResult.AuthorizationFound(new PspResult.Approved("auth-1")));
        assertThat(classifier.classifyEnquiryResponse(
                200,
                bytes("{\"id\":\"capture-1\",\"authorization_id\":\"auth-1\","
                        + "\"status\":\"captured\",\"decline_code\":null}"),
                false
        )).isEqualTo(new PspEnquiryResult.CaptureFound(new CaptureResult.Captured("capture-1")));
    }

    @Test
    void captureHttpStatusesUseCaptureSpecificOverridesAndPreserveOtherRows() {
        assertThat(classifier.classifyCaptureResponse(404, new byte[0]))
                .isEqualTo(new CaptureResult.Unknown("capture_authorization_not_found"));
        assertThat(classifier.classifyCaptureResponse(409, bytes("{\"code\":\"already_captured\"}")))
                .isEqualTo(new CaptureResult.Unknown("capture_conflict"));
        assertThat(classifier.classifyCaptureResponse(422, new byte[0]))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("http_422"));
        assertThat(classifier.classifyCaptureResponse(400, new byte[0]))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("http_400"));
        assertThat(classifier.classifyCaptureResponse(401, new byte[0]))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyCaptureResponse(403, new byte[0]))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyCaptureResponse(429, new byte[0]))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("http_429"));
        for (int status : new int[]{500, 502, 503, 599}) {
            assertThat(classifier.classifyCaptureResponse(status, new byte[0]))
                    .isEqualTo(new CaptureResult.Unknown("http_5xx"));
        }
        for (int status : new int[]{100, 199, 300, 302, 499}) {
            assertThat(classifier.classifyCaptureResponse(status, new byte[0]))
                    .as("status=%s", status)
                    .isEqualTo(new CaptureResult.Unknown("unexpected_http_status"));
        }
        assertThat(logAppender.list)
                .filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(ILoggingEvent::getFormattedMessage)
                .contains(
                        "PSP capture authorization not found status=404",
                        "PSP capture conflict status=409",
                        "PSP rejected capture request status=422"
                );
    }

    @Test
    void captureTransportFailuresMatchAuthorizationClassification() {
        assertThat(classifier.classifyCaptureException(new ConnectException()))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("connection_refused"));
        assertThat(classifier.classifyCaptureException(new UnknownHostException()))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("unknown_host"));
        assertThat(classifier.classifyCaptureException(new HttpConnectTimeoutException("connect")))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("connect_timeout"));
        assertThat(classifier.classifyCaptureException(new SSLHandshakeException("handshake")))
                .isEqualTo(new CaptureResult.RejectedBeforeSend("ssl_handshake_failed"));
        assertThat(classifier.classifyCaptureException(new HttpTimeoutException("read")))
                .isEqualTo(new CaptureResult.Unknown("read_timeout"));
        assertThat(classifier.classifyCaptureException(new IOException("reset")))
                .isEqualTo(new CaptureResult.Unknown("io_error"));
        assertThat(classifier.classifyCaptureException(new InterruptedException()))
                .isEqualTo(new CaptureResult.Unknown("interrupted"));
        assertThat(classifier.classifyCaptureException(new IllegalStateException("other")))
                .isEqualTo(new CaptureResult.Unknown("unexpected_error"));
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
