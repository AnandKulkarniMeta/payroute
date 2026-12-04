package com.payroute.psp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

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

    @AfterEach
    void clearInterruptFlag() {
        Thread.interrupted();
    }

    @Test
    void classifiesWellFormedAuthorizationResponses() {
        assertThat(classifier.classifyResponse(200, bytes(
                "{\"id\":\"psp-1\",\"status\":\"approved\",\"decline_code\":null}"
        ))).isEqualTo(new PspResult.Approved("psp-1"));

        assertThat(classifier.classifyResponse(200, bytes(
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
            assertThat(classifier.classifyResponse(200, bytes(body)))
                    .as("body=%s", body)
                    .isEqualTo(new PspResult.Unknown("malformed_response"));
        }
    }

    @Test
    void classifiesEveryHttpStatusFamily() {
        assertThat(classifier.classifyResponse(400, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_400"));
        assertThat(classifier.classifyResponse(422, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_422"));
        assertThat(classifier.classifyResponse(401, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyResponse(403, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("psp_credentials_rejected"));
        assertThat(classifier.classifyResponse(409, new byte[0]))
                .isEqualTo(new PspResult.Unknown("idempotency_conflict"));
        assertThat(classifier.classifyResponse(429, new byte[0]))
                .isEqualTo(new PspResult.RejectedBeforeSend("http_429"));
        for (int status : new int[]{500, 502, 503, 599}) {
            assertThat(classifier.classifyResponse(status, new byte[0]))
                    .isEqualTo(new PspResult.Unknown("http_5xx"));
        }
        for (int status : new int[]{100, 199, 300, 302, 404, 499}) {
            assertThat(classifier.classifyResponse(status, new byte[0]))
                    .as("status=%s", status)
                    .isEqualTo(new PspResult.Unknown("unexpected_http_status"));
        }
    }

    @Test
    void classifiesTransportFailuresAndChecksConnectTimeoutBeforeReadTimeout() {
        assertThat(classifier.classifyException(new ConnectException()))
                .isEqualTo(new PspResult.RejectedBeforeSend("connection_refused"));
        assertThat(classifier.classifyException(new UnknownHostException()))
                .isEqualTo(new PspResult.RejectedBeforeSend("unknown_host"));

        HttpConnectTimeoutException connectTimeout = new HttpConnectTimeoutException("connect");
        assertThat(connectTimeout).isInstanceOf(HttpTimeoutException.class);
        assertThat(classifier.classifyException(connectTimeout))
                .isEqualTo(new PspResult.RejectedBeforeSend("connect_timeout"));

        assertThat(classifier.classifyException(new SSLHandshakeException("handshake")))
                .isEqualTo(new PspResult.RejectedBeforeSend("ssl_handshake_failed"));
        assertThat(classifier.classifyException(new IOException("wrapped", new SSLHandshakeException("handshake"))))
                .isEqualTo(new PspResult.RejectedBeforeSend("ssl_handshake_failed"));
        assertThat(classifier.classifyException(new HttpTimeoutException("read")))
                .isEqualTo(new PspResult.Unknown("read_timeout"));
        assertThat(classifier.classifyException(new IOException("reset")))
                .isEqualTo(new PspResult.Unknown("io_error"));
        assertThat(classifier.classifyException(new IllegalStateException("other")))
                .isEqualTo(new PspResult.Unknown("unexpected_error"));

        assertThat(classifier.classifyException(new InterruptedException()))
                .isEqualTo(new PspResult.Unknown("interrupted"));
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
