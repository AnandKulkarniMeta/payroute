package com.payroute.webhook;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class WebhookRequestSizeFilter extends OncePerRequestFilter {

    private final WebhookPropertiesRegistry propertiesRegistry;
    private final WebhookMetrics metrics;

    public WebhookRequestSizeFilter(WebhookPropertiesRegistry propertiesRegistry, WebhookMetrics metrics) {
        this.propertiesRegistry = propertiesRegistry;
        this.metrics = metrics;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod())
                || !request.getServletPath().matches("/v1/webhooks/[a-z0-9_-]+");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        int maxBodySize = propertiesRegistry.find(request.getServletPath().substring("/v1/webhooks/".length()))
                .map(WebhookPropertiesRegistry.WebhookConfig::maxBodySize)
                .orElse(0);
        if (maxBodySize == 0) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(maxBodySize + 1);
        if (body.length > maxBodySize) {
            metrics.rejected("body_size");
            writeRejection(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "body_too_large");
            return;
        }
        if (!isJson(request.getContentType())) {
            metrics.rejected("content_type");
            writeRejection(response, HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE, "unsupported_content_type");
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            MediaType parsed = MediaType.parseMediaType(contentType);
            return MediaType.APPLICATION_JSON.getType().equals(parsed.getType())
                    && MediaType.APPLICATION_JSON.getSubtype().equals(parsed.getSubtype());
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private void writeRejection(HttpServletResponse response, int status, String error) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":\"" + error + "\"}");
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("Asynchronous webhook reads are not supported");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
