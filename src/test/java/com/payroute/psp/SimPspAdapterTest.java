package com.payroute.psp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SimPspAdapterTest {

    @Test
    void classifiesARealConnectionRefusalAsRejectedBeforeSend() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        PspSimpspProperties properties = new PspSimpspProperties();
        properties.setBaseUrl(URI.create("http://127.0.0.1:" + port));
        properties.setConnectTimeout(Duration.ofMillis(500));
        properties.setReadTimeout(Duration.ofSeconds(1));
        PspOutcomeClassifier classifier = new PspOutcomeClassifier(new ObjectMapper());
        SimPspAdapter adapter = new SimPspAdapter(
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(properties.getConnectTimeout())
                        .build(),
                properties,
                classifier
        );

        assertThat(adapter.authorise(new AuthRequest("intent-1", 250, "INR"), "payroute-intent-auth-1"))
                .isEqualTo(new PspResult.RejectedBeforeSend("connection_refused"));
    }

    @Test
    void canonicalRequestBytesAndHashAreStableAndUseRequiredFieldOrder() {
        AuthRequest first = new AuthRequest("intent-\"1", 250, "INR");
        AuthRequest second = new AuthRequest("intent-\"1", 250, "INR");

        assertThat(first.canonicalBody()).containsExactly(
                "{\"reference\":\"intent-\\\"1\",\"amount_minor\":250,\"currency\":\"INR\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
        assertThat(first.canonicalBody()).containsExactly(second.canonicalBody());
        assertThat(first.requestHash()).isEqualTo(second.requestHash());
    }
}
