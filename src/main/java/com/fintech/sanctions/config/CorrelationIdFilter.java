package com.fintech.sanctions.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Servlet filter that attaches a sanitized correlation ID to every incoming HTTP request.
 * Stores the ID in SLF4J MDC so all downstream log lines for the request share the same trace ID,
 * echoes it back in the response header, and logs request latency without capturing PII.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";

    // Restrict incoming IDs to safe characters/length to prevent log-forging (CRLF injection)
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Logger log = LoggerFactory.getLogger(CorrelationIdFilter.class);

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        // Reuse a valid client-supplied correlation ID or generate a fresh UUID
        String correlationId = resolveCorrelationId(request.getHeader(CORRELATION_ID_HEADER));
        long startNanos = System.nanoTime();

        // Bind to MDC for Logback output and echo the ID to the caller
        MDC.put(MDC_KEY, correlationId);
        response.setHeader(CORRELATION_ID_HEADER, correlationId);

        try {
            // Continue executing the rest of the filter chain and controller
            filterChain.doFilter(request, response);
        } finally {
            // Always record request completion timing and clear MDC to avoid leaking IDs across pooled threads
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            log.info("HTTP {} {} -> {} ({} ms)",
                    request.getMethod(),
                    request.getRequestURI(),
                    response.getStatus(),
                    durationMs);
            MDC.remove(MDC_KEY);
        }
    }

    /**
     * Validates an incoming correlation ID header against an allowlist pattern.
     * Falls back to a random UUID if the header is missing or contains unsafe characters.
     */
    private String resolveCorrelationId(String incoming) {
        if (incoming != null && SAFE_ID_PATTERN.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }
}
