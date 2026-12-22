package com.fintech.sanctions.config;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CorrelationIdFilter}, verifying header propagation,
 * MDC cleanup after request completion, and rejection of unsafe header values.
 */
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @Test
    void propagatesValidIncomingCorrelationIdAndClearsMdc() throws Exception {
        // Arrange a request carrying a valid client-supplied correlation ID
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health");
        request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "req-12345");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> observedMdc = new AtomicReference<>();

        // Act: capture the MDC value while the request is executing inside the filter chain
        filter.doFilter(request, response, (req, res) -> observedMdc.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        // Assert: ID was visible in MDC, echoed on response, and cleared after completion
        assertThat(observedMdc.get()).isEqualTo("req-12345");
        assertThat(response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER)).isEqualTo("req-12345");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void replacesUnsafeHeaderWithGeneratedUuid() throws Exception {
        // Arrange a request with CRLF characters simulating a log-injection attempt
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/screen");
        request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "bad\nid\rvalue");
        MockHttpServletResponse response = new MockHttpServletResponse();

        // Act: run through the filter
        filter.doFilter(request, response, new MockFilterChain());

        // Assert: unsafe value is discarded in favor of a generated UUID and MDC is cleared
        String header = response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(header).isNotBlank().doesNotContain("\n", "\r", "bad");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }
}
