package com.payroute.psp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;

@Component
public class PspOutcomeClassifier {

    private static final Logger log = LoggerFactory.getLogger(PspOutcomeClassifier.class);

    private final ObjectMapper objectMapper;

    public PspOutcomeClassifier(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public PspResult classifyResponse(HttpResponse<byte[]> response) {
        return classifyResponse(response.statusCode(), response.body());
    }

    PspResult classifyResponse(int status, byte[] body) {
        if (status == 200) {
            return classifySuccessBody(body);
        }
        if (status == 400 || status == 422 || status == 429) {
            return new PspResult.RejectedBeforeSend("http_" + status);
        }
        if (status == 401 || status == 403) {
            log.error("PSP credentials rejected status={}", status);
            return new PspResult.RejectedBeforeSend("psp_credentials_rejected");
        }
        if (status == 409) {
            log.error("PSP idempotency conflict status=409");
            return new PspResult.Unknown("idempotency_conflict");
        }
        if (status >= 500 && status <= 599) {
            return new PspResult.Unknown("http_5xx");
        }
        return new PspResult.Unknown("unexpected_http_status");
    }

    public PspResult classifyException(Exception exception) {
        if (hasCause(exception, HttpConnectTimeoutException.class)) {
            return new PspResult.RejectedBeforeSend("connect_timeout");
        }
        if (hasCause(exception, UnknownHostException.class)) {
            return new PspResult.RejectedBeforeSend("unknown_host");
        }
        if (hasCause(exception, ConnectException.class)) {
            return new PspResult.RejectedBeforeSend("connection_refused");
        }
        if (hasCause(exception, SSLHandshakeException.class)) {
            return new PspResult.RejectedBeforeSend("ssl_handshake_failed");
        }
        if (hasCause(exception, HttpTimeoutException.class)) {
            return new PspResult.Unknown("read_timeout");
        }
        if (hasCause(exception, InterruptedException.class)) {
            Thread.currentThread().interrupt();
            return new PspResult.Unknown("interrupted");
        }
        if (hasCause(exception, IOException.class)) {
            return new PspResult.Unknown("io_error");
        }
        return new PspResult.Unknown("unexpected_error");
    }

    private boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private PspResult classifySuccessBody(byte[] body) {
        try {
            JsonNode json = objectMapper.readTree(body);
            if (json == null || !json.isObject()
                    || !json.hasNonNull("id") || !json.get("id").isTextual()
                    || json.get("id").textValue().isBlank()
                    || !json.hasNonNull("status") || !json.get("status").isTextual()
                    || !json.has("decline_code")) {
                return malformedResponse();
            }
            String status = json.get("status").textValue();
            JsonNode declineCode = json.get("decline_code");
            if ("approved".equals(status) && declineCode.isNull()) {
                return new PspResult.Approved(json.get("id").textValue());
            }
            if ("declined".equals(status) && declineCode.isTextual() && !declineCode.textValue().isBlank()) {
                return new PspResult.Declined(declineCode.textValue());
            }
            return malformedResponse();
        } catch (IOException | RuntimeException exception) {
            return malformedResponse();
        }
    }

    private PspResult malformedResponse() {
        return new PspResult.Unknown("malformed_response");
    }
}
