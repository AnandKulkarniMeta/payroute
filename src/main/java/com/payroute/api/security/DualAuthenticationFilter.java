package com.payroute.api.security;

import com.payroute.api.error.ProblemResponseWriter;
import com.payroute.common.RequestHasher;
import com.payroute.intent.MerchantEntity;
import com.payroute.intent.MerchantRepository;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Authenticates requests via either Bearer JWT (all roles) or X-API-Key (MERCHANT).
 * Rejects requests carrying both headers simultaneously with HTTP 400.
 * Never logs raw API keys or tokens.
 */
public class DualAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final MerchantRepository merchantRepository;
    private final ProblemResponseWriter problemWriter;

    public DualAuthenticationFilter(JwtService jwtService,
                                    MerchantRepository merchantRepository,
                                    ProblemResponseWriter problemWriter) {
        this.jwtService = jwtService;
        this.merchantRepository = merchantRepository;
        this.problemWriter = problemWriter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        String apiKeyHeader = request.getHeader(API_KEY_HEADER);

        boolean hasAuth = authHeader != null && !authHeader.isBlank();
        boolean hasApiKey = apiKeyHeader != null && !apiKeyHeader.isBlank();

        if (hasAuth && hasApiKey) {
            problemWriter.write(
                    response,
                    request,
                    HttpStatus.BAD_REQUEST,
                    "conflicting_auth_headers",
                    "Provide either Authorization or X-API-Key header, never both"
            );
            return;
        }

        if (!hasAuth && !hasApiKey) {
            filterChain.doFilter(request, response);
            return;
        }

        if (hasApiKey) {
            if (!authenticateApiKey(apiKeyHeader.trim(), request, response)) {
                return;
            }
        } else {
            if (!authenticateJwt(authHeader.trim(), request, response)) {
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private boolean authenticateApiKey(String rawApiKey,
                                       HttpServletRequest request,
                                       HttpServletResponse response) throws IOException {
        String presentedHash = RequestHasher.sha256Hex(rawApiKey);
        Optional<MerchantEntity> merchantOpt = merchantRepository.findByApiKeyHash(presentedHash);
        if (merchantOpt.isEmpty() || !RequestHasher.constantTimeEquals(merchantOpt.get().getApiKeyHash(), presentedHash)) {
            problemWriter.write(response, request, HttpStatus.UNAUTHORIZED, "invalid_api_key", "Invalid API key");
            return false;
        }

        MerchantEntity merchant = merchantOpt.get();
        if (!merchant.isActive()) {
            problemWriter.write(
                    response,
                    request,
                    HttpStatus.FORBIDDEN,
                    "merchant_inactive",
                    "Merchant account is not ACTIVE"
            );
            return false;
        }

        setAuthentication(new PayRoutePrincipal(merchant.getId(), Role.MERCHANT, "merchant:" + merchant.getId()));
        return true;
    }

    private boolean authenticateJwt(String authHeader,
                                    HttpServletRequest request,
                                    HttpServletResponse response) throws IOException {
        if (!authHeader.startsWith(BEARER_PREFIX)) {
            problemWriter.write(response, request, HttpStatus.UNAUTHORIZED, "invalid_token", "Expected Bearer token");
            return false;
        }

        String token = authHeader.substring(BEARER_PREFIX.length()).trim();
        JwtService.ParsedJwt parsed;
        try {
            parsed = jwtService.parseAndVerify(token);
        } catch (JwtException ex) {
            problemWriter.write(response, request, HttpStatus.UNAUTHORIZED, "invalid_token", "Invalid or expired JWT");
            return false;
        }

        if (parsed.role() == Role.MERCHANT) {
            Optional<MerchantEntity> merchantOpt = merchantRepository.findById(parsed.merchantId());
            if (merchantOpt.isEmpty()) {
                problemWriter.write(response, request, HttpStatus.UNAUTHORIZED, "unknown_merchant", "Merchant not found");
                return false;
            }
            if (!merchantOpt.get().isActive()) {
                problemWriter.write(
                        response,
                        request,
                        HttpStatus.FORBIDDEN,
                        "merchant_inactive",
                        "Merchant account is not ACTIVE"
                );
                return false;
            }
        }

        String actor = parsed.role().name().toLowerCase() + ":" + parsed.subject();
        setAuthentication(new PayRoutePrincipal(parsed.merchantId(), parsed.role(), actor));
        return true;
    }

    private void setAuthentication(PayRoutePrincipal principal) {
        var authentication = new UsernamePasswordAuthenticationToken(
                principal,
                null,
                List.of(new SimpleGrantedAuthority(principal.role().authority()))
        );
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
