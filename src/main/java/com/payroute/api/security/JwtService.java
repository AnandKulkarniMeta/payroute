package com.payroute.api.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * HS256 JWT parser and token helper.
 * Note: Portfolio/dev builds use HS256 from an env secret; production deployments
 * should use asymmetric keys (RS256/EdDSA via JWKS) with automated key rotation.
 */
@Component
public class JwtService {

    private final SecretKey signingKey;
    private final String issuer;
    private final Clock clock;

    public JwtService(
            @Value("${payroute.security.jwt.secret}") String secret,
            @Value("${payroute.security.jwt.issuer}") String issuer,
            Clock clock) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("payroute.security.jwt.secret must be at least 32 bytes for HS256");
        }
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.issuer = issuer;
        this.clock = clock;
    }

    public ParsedJwt parseAndVerify(String token) throws JwtException {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .requireIssuer(issuer)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        String subject = claims.getSubject();
        String roleStr = claims.get("role", String.class);
        if (subject == null || subject.isBlank() || roleStr == null || roleStr.isBlank()) {
            throw new JwtException("Missing required subject or role claim");
        }

        Role role;
        try {
            role = Role.valueOf(roleStr);
        } catch (IllegalArgumentException ex) {
            throw new JwtException("Unsupported role claim: " + roleStr, ex);
        }

        String merchantIdRaw = claims.get("merchantId", String.class);
        UUID merchantId = null;
        if (role == Role.MERCHANT) {
            if (merchantIdRaw == null || merchantIdRaw.isBlank()) {
                throw new JwtException("MERCHANT JWT must carry merchantId claim");
            }
            try {
                merchantId = UUID.fromString(merchantIdRaw);
            } catch (IllegalArgumentException ex) {
                throw new JwtException("Invalid merchantId UUID claim", ex);
            }
        }
        return new ParsedJwt(subject, role, merchantId);
    }

    public String issueToken(String subject, Role role, UUID merchantId, Instant expiresAt) {
        var builder = Jwts.builder()
                .subject(subject)
                .issuer(issuer)
                .claim("role", role.name())
                .issuedAt(Date.from(clock.instant()))
                .expiration(Date.from(expiresAt));
        if (merchantId != null) {
            builder.claim("merchantId", merchantId.toString());
        }
        return builder.signWith(signingKey, Jwts.SIG.HS256).compact();
    }

    public record ParsedJwt(String subject, Role role, UUID merchantId) {
    }
}
