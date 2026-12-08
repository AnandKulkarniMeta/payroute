package com.payroute.psp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import java.net.ServerSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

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

    @Test
    void captureUsesStoredAuthorizationIdempotencyKeyAndCanonicalBody() throws Exception {
        AtomicReference<String> requestPath = new AtomicReference<>();
        AtomicReference<String> idempotencyKey = new AtomicReference<>();
        AtomicReference<byte[]> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/authorizations/auth-1/capture", exchange -> {
            requestPath.set(exchange.getRequestURI().getPath());
            idempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            requestBody.set(exchange.getRequestBody().readAllBytes());
            byte[] body = """
                    {"id":"capture-1","authorization_id":"auth-1","status":"captured","decline_code":null}
                    """.strip().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            PspSimpspProperties properties = new PspSimpspProperties();
            properties.setBaseUrl(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            properties.setConnectTimeout(Duration.ofMillis(500));
            properties.setReadTimeout(Duration.ofSeconds(1));
            SimPspAdapter adapter = new SimPspAdapter(
                    HttpClient.newBuilder()
                            .version(HttpClient.Version.HTTP_1_1)
                            .connectTimeout(properties.getConnectTimeout())
                            .build(),
                    properties,
                    new PspOutcomeClassifier(new ObjectMapper())
            );
            CaptureRequest request = new CaptureRequest(
                    "auth-1", 250, "payroute-intent-capture-1"
            );

            assertThat(adapter.capture(request)).isEqualTo(new CaptureResult.Captured("capture-1"));
            assertThat(requestPath.get()).isEqualTo("/v1/authorizations/auth-1/capture");
            assertThat(idempotencyKey.get()).isEqualTo("payroute-intent-capture-1");
            assertThat(requestBody.get()).containsExactly(
                    "{\"amount_minor\":250}".getBytes(StandardCharsets.UTF_8)
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void authorizationEnquiryUsesEncodedOriginalIdempotencyKey() throws Exception {
        AtomicReference<String> requestMethod = new AtomicReference<>();
        AtomicReference<String> requestPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/authorizations/by-key/", exchange -> {
            requestMethod.set(exchange.getRequestMethod());
            requestPath.set(exchange.getRequestURI().getRawPath());
            byte[] body = """
                    {"id":"auth-1","status":"approved","decline_code":null}
                    """.strip().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            PspSimpspProperties properties = new PspSimpspProperties();
            properties.setBaseUrl(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            properties.setReadTimeout(Duration.ofSeconds(1));
            SimPspAdapter adapter = new SimPspAdapter(
                    HttpClient.newHttpClient(),
                    properties,
                    new PspOutcomeClassifier(new ObjectMapper())
            );

            assertThat(adapter.enquireAuthorization("key/with space"))
                    .isEqualTo(new PspEnquiryResult.AuthorizationFound(new PspResult.Approved("auth-1")));
            assertThat(requestMethod.get()).isEqualTo("GET");
            assertThat(requestPath.get())
                    .isEqualTo("/v1/authorizations/by-key/key%2Fwith%20space");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void captureCanonicalRequestBytesAndHashAreStable() {
        CaptureRequest first = new CaptureRequest("psp-auth-1", 250, "capture-key");
        CaptureRequest second = new CaptureRequest("psp-auth-1", 250, "capture-key");

        assertThat(first.canonicalBody()).containsExactly(
                "{\"amount_minor\":250}".getBytes(StandardCharsets.UTF_8)
        );
        assertThat(first.canonicalBody()).containsExactly(second.canonicalBody());
        assertThat(first.requestHash()).isEqualTo(second.requestHash());
    }
}
