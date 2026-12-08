package com.payroute.psp;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

public class SimPspAdapter implements PspAdapter {

    private final String pspCode;
    private final HttpClient httpClient;
    private final PspConnectionProperties properties;
    private final PspOutcomeClassifier classifier;

    public SimPspAdapter(HttpClient simpspHttpClient,
                         PspConnectionProperties properties,
                         PspOutcomeClassifier classifier) {
        this("simpsp", simpspHttpClient, properties, classifier);
    }

    public SimPspAdapter(String pspCode,
                         HttpClient httpClient,
                         PspConnectionProperties properties,
                         PspOutcomeClassifier classifier) {
        this.pspCode = pspCode;
        this.httpClient = httpClient;
        this.properties = properties;
        this.classifier = classifier;
    }

    @Override
    public String pspCode() {
        return pspCode;
    }

    @Override
    public PspResult authorise(AuthRequest request, String idempotencyKey) {
        try {
            URI endpoint = properties.getBaseUrl().resolve("/v1/authorizations");
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                    .timeout(properties.getReadTimeout())
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(request.canonicalBody()))
                    .build();
            HttpResponse<byte[]> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
            return classifier.classifyAuthorizationResponse(response);
        } catch (Exception exception) {
            return classifier.classifyAuthorizationException(exception);
        }
    }

    @Override
    public CaptureResult capture(CaptureRequest request) {
        try {
            URI endpoint = properties.getBaseUrl().resolve(
                    "/v1/authorizations/" + request.authorizationId() + "/capture"
            );
            HttpRequest httpRequest = HttpRequest.newBuilder(endpoint)
                    .timeout(properties.getReadTimeout())
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", request.idempotencyKey())
                    .POST(HttpRequest.BodyPublishers.ofByteArray(request.canonicalBody()))
                    .build();
            HttpResponse<byte[]> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
            return classifier.classifyCaptureResponse(response);
        } catch (Exception exception) {
            return classifier.classifyCaptureException(exception);
        }
    }

    @Override
    public PspEnquiryResult enquireAuthorization(String idempotencyKey) {
        return enquire("/v1/authorizations/by-key/" + encodePathSegment(idempotencyKey), true);
    }

    @Override
    public PspEnquiryResult enquireCapture(String idempotencyKey) {
        return enquire("/v1/captures/by-key/" + encodePathSegment(idempotencyKey), false);
    }

    private PspEnquiryResult enquire(String path, boolean authorization) {
        try {
            HttpRequest request = HttpRequest.newBuilder(properties.getBaseUrl().resolve(path))
                    .timeout(properties.getReadTimeout())
                    .GET()
                    .build();
            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return classifier.classifyEnquiryResponse(response.statusCode(), response.body(), authorization);
        } catch (Exception exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new PspEnquiryResult.Unavailable(classifier.classifyEnquiryException(exception));
        }
    }

    private String encodePathSegment(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
