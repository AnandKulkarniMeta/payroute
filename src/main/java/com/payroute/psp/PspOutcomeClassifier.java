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

    public PspResult classifyAuthorizationResponse(HttpResponse<byte[]> response) {
        return asAuthorizationResult(classifyResponse(
                response.statusCode(), response.body(), PspOperation.AUTH
        ));
    }

    PspResult classifyAuthorizationResponse(int status, byte[] body) {
        return asAuthorizationResult(classifyResponse(status, body, PspOperation.AUTH));
    }

    public CaptureResult classifyCaptureResponse(HttpResponse<byte[]> response) {
        return asCaptureResult(classifyResponse(
                response.statusCode(), response.body(), PspOperation.CAPTURE
        ));
    }

    CaptureResult classifyCaptureResponse(int status, byte[] body) {
        return asCaptureResult(classifyResponse(status, body, PspOperation.CAPTURE));
    }

    public PspResult classifyAuthorizationException(Exception exception) {
        return asAuthorizationResult(classifyExceptionOutcome(exception));
    }

    public CaptureResult classifyCaptureException(Exception exception) {
        return asCaptureResult(classifyExceptionOutcome(exception));
    }

    public PspEnquiryResult classifyEnquiryResponse(int status, byte[] body, boolean authorization) {
        if (status == 404) {
            try {
                JsonNode json = objectMapper.readTree(body);
                if (json != null && json.isObject()
                        && json.size() == 1
                        && json.has("code")
                        && "not_found".equals(json.get("code").textValue())) {
                    return new PspEnquiryResult.NotFound();
                }
            } catch (IOException | RuntimeException exception) {
                return new PspEnquiryResult.Unavailable("malformed_not_found_response");
            }
            return new PspEnquiryResult.Unavailable("unstructured_not_found_response");
        }
        if (status != 200) {
            return new PspEnquiryResult.Unavailable("http_" + status);
        }
        Classification classification = classifyResponse(
                status,
                body,
                authorization ? PspOperation.AUTH : PspOperation.CAPTURE
        );
        if (authorization) {
            PspResult result = asAuthorizationResult(classification);
            return result instanceof PspResult.Approved || result instanceof PspResult.Declined
                    ? new PspEnquiryResult.AuthorizationFound(result)
                    : new PspEnquiryResult.Unavailable("malformed_status_response");
        }
        CaptureResult result = asCaptureResult(classification);
        return result instanceof CaptureResult.Captured || result instanceof CaptureResult.Declined
                ? new PspEnquiryResult.CaptureFound(result)
                : new PspEnquiryResult.Unavailable("malformed_status_response");
    }

    public String classifyEnquiryException(Exception exception) {
        if (hasCause(exception, HttpTimeoutException.class)
                || hasCause(exception, IOException.class)
                || hasCause(exception, InterruptedException.class)) {
            return "connection_unavailable";
        }
        return "unexpected_error";
    }

    PspResult classifyException(Exception exception) {
        return asAuthorizationResult(classifyExceptionOutcome(exception));
    }

    private Classification classifyResponse(int status, byte[] body, PspOperation operation) {
        if (status == 200) {
            return classifySuccessBody(body, operation);
        }
        if (operation == PspOperation.CAPTURE) {
            if (status == 404) {
                log.error("PSP capture authorization not found status=404");
                return Classification.unknown("capture_authorization_not_found");
            }
            if (status == 409) {
                log.error("PSP capture conflict status=409");
                return Classification.unknown("capture_conflict");
            }
            if (status == 422) {
                log.error("PSP rejected capture request status=422");
                return Classification.rejected("http_422");
            }
        }
        if (status == 400 || status == 422 || status == 429) {
            return Classification.rejected("http_" + status);
        }
        if (status == 401 || status == 403) {
            log.error("PSP credentials rejected status={}", status);
            return Classification.rejected("psp_credentials_rejected");
        }
        if (status == 409) {
            log.error("PSP idempotency conflict status=409");
            return Classification.unknown("idempotency_conflict");
        }
        if (status >= 500 && status <= 599) {
            return Classification.unknown("http_5xx");
        }
        return Classification.unknown("unexpected_http_status");
    }

    private Classification classifyExceptionOutcome(Exception exception) {
        if (hasCause(exception, HttpConnectTimeoutException.class)) {
            return Classification.rejected("connect_timeout");
        }
        if (hasCause(exception, UnknownHostException.class)) {
            return Classification.rejected("unknown_host");
        }
        if (hasCause(exception, ConnectException.class)) {
            return Classification.rejected("connection_refused");
        }
        if (hasCause(exception, SSLHandshakeException.class)) {
            return Classification.rejected("ssl_handshake_failed");
        }
        if (hasCause(exception, HttpTimeoutException.class)) {
            return Classification.unknown("read_timeout");
        }
        if (hasCause(exception, InterruptedException.class)) {
            Thread.currentThread().interrupt();
            return Classification.unknown("interrupted");
        }
        if (hasCause(exception, IOException.class)) {
            return Classification.unknown("io_error");
        }
        return Classification.unknown("unexpected_error");
    }

    private boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }

    private Classification classifySuccessBody(byte[] body, PspOperation operation) {
        try {
            JsonNode json = objectMapper.readTree(body);
            if (!hasText(json, "id")
                    || !hasText(json, "status")
                    || !json.has("decline_code")) {
                return malformedResponse();
            }
            JsonNode declineCode = json.get("decline_code");
            if (operation == PspOperation.AUTH) {
                String status = json.get("status").textValue();
                if ("approved".equals(status) && declineCode.isNull()) {
                    return Classification.success(json.get("id").textValue());
                }
                if ("declined".equals(status) && hasText(declineCode)) {
                    return Classification.declined(declineCode.textValue());
                }
                return malformedResponse();
            }

            if (!hasText(json, "authorization_id")) {
                return malformedResponse();
            }
            String status = json.get("status").textValue();
            if ("captured".equals(status) && declineCode.isNull()) {
                return Classification.success(json.get("id").textValue());
            }
            if ("declined".equals(status) && hasText(declineCode)) {
                return Classification.declined(declineCode.textValue());
            }
            return malformedResponse();
        } catch (IOException | RuntimeException exception) {
            return malformedResponse();
        }
    }

    private boolean hasText(JsonNode json, String field) {
        return json != null
                && json.isObject()
                && json.hasNonNull(field)
                && json.get(field).isTextual()
                && !json.get(field).textValue().isBlank();
    }

    private boolean hasText(JsonNode node) {
        return node != null && node.isTextual() && !node.textValue().isBlank();
    }

    private Classification malformedResponse() {
        return Classification.unknown("malformed_response");
    }

    private PspResult asAuthorizationResult(Classification classification) {
        return switch (classification.kind()) {
            case SUCCESS -> new PspResult.Approved(classification.value());
            case DECLINED -> new PspResult.Declined(classification.value());
            case REJECTED -> new PspResult.RejectedBeforeSend(classification.value());
            case UNKNOWN -> new PspResult.Unknown(classification.value());
        };
    }

    private CaptureResult asCaptureResult(Classification classification) {
        return switch (classification.kind()) {
            case SUCCESS -> new CaptureResult.Captured(classification.value());
            case DECLINED -> new CaptureResult.Declined(classification.value());
            case REJECTED -> new CaptureResult.RejectedBeforeSend(classification.value());
            case UNKNOWN -> new CaptureResult.Unknown(classification.value());
        };
    }

    private enum Kind {
        SUCCESS,
        DECLINED,
        REJECTED,
        UNKNOWN
    }

    private record Classification(Kind kind, String value) {
        private static Classification success(String pspRef) {
            return new Classification(Kind.SUCCESS, pspRef);
        }

        private static Classification declined(String code) {
            return new Classification(Kind.DECLINED, code);
        }

        private static Classification rejected(String reason) {
            return new Classification(Kind.REJECTED, reason);
        }

        private static Classification unknown(String reason) {
            return new Classification(Kind.UNKNOWN, reason);
        }
    }
}
