package com.payroute.webhook;

import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class WebhookSignatureVerifier {

    private static final Pattern UNIX_SECONDS = Pattern.compile("[0-9]+");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private final Clock clock;

    public WebhookSignatureVerifier(Clock clock) {
        this.clock = clock;
    }

    public boolean verify(
            byte[] rawBody,
            String signatureHeader,
            List<String> configuredSecrets,
            Duration tolerance
    ) {
        return verifyAndGetTimestamp(rawBody, signatureHeader, configuredSecrets, tolerance).isPresent();
    }

    public Optional<Instant> verifyAndGetTimestamp(
            byte[] rawBody,
            String signatureHeader,
            List<String> configuredSecrets,
            Duration tolerance
    ) {
        if (rawBody == null || configuredSecrets == null || configuredSecrets.isEmpty()
                || tolerance == null || tolerance.isNegative()) {
            return Optional.empty();
        }
        if (configuredSecrets.stream().anyMatch(secret -> secret == null || secret.length() < 32)) {
            return Optional.empty();
        }

        ParsedHeader parsed = parseHeader(signatureHeader);
        if (parsed == null || !withinTolerance(parsed.epochSeconds(), tolerance)) {
            return Optional.empty();
        }

        boolean matched = false;
        for (String secret : configuredSecrets) {
            byte[] expected = calculateSignature(secret, parsed.timestampText(), rawBody);
            for (byte[] candidate : parsed.signatures()) {
                matched = MessageDigest.isEqual(expected, candidate) | matched;
            }
        }
        return matched ? Optional.of(Instant.ofEpochSecond(parsed.epochSeconds())) : Optional.empty();
    }

    private boolean withinTolerance(long epochSeconds, Duration tolerance) {
        try {
            Instant signedAt = Instant.ofEpochSecond(epochSeconds);
            Duration difference = Duration.between(signedAt, clock.instant()).abs();
            return difference.compareTo(tolerance) <= 0;
        } catch (DateTimeException | ArithmeticException exception) {
            return false;
        }
    }

    private ParsedHeader parseHeader(String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isEmpty()) {
            return null;
        }

        String timestampText = null;
        List<byte[]> signatures = new ArrayList<>();
        for (String component : signatureHeader.split(",", -1)) {
            int equalsIndex = component.indexOf('=');
            if (component.isEmpty() || equalsIndex <= 0
                    || equalsIndex == component.length() - 1
                    || component.indexOf('=', equalsIndex + 1) >= 0) {
                return null;
            }

            String key = component.substring(0, equalsIndex);
            String value = component.substring(equalsIndex + 1);
            if ("t".equals(key)) {
                if (timestampText != null || !UNIX_SECONDS.matcher(value).matches()) {
                    return null;
                }
                timestampText = value;
            } else if ("v1".equals(key)) {
                if (!SHA256_HEX.matcher(value).matches()) {
                    return null;
                }
                signatures.add(HexFormat.of().parseHex(value));
            } else {
                return null;
            }
        }

        if (timestampText == null || signatures.isEmpty()) {
            return null;
        }
        try {
            return new ParsedHeader(Long.parseLong(timestampText), timestampText, signatures);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private byte[] calculateSignature(String secret, String timestampText, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestampText.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) '.');
            mac.update(rawBody);
            return mac.doFinal();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", exception);
        }
    }

    private record ParsedHeader(long epochSeconds, String timestampText, List<byte[]> signatures) {
    }
}
