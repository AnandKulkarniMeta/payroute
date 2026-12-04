package com.payroute.psp;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

@Component
public class SimPspAdapter implements PspAdapter {

    private final HttpClient httpClient;
    private final PspSimpspProperties properties;
    private final PspOutcomeClassifier classifier;

    public SimPspAdapter(HttpClient simpspHttpClient,
                         PspSimpspProperties properties,
                         PspOutcomeClassifier classifier) {
        this.httpClient = simpspHttpClient;
        this.properties = properties;
        this.classifier = classifier;
    }

    @Override
    public String pspCode() {
        return "simpsp";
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
}
