package com.example.training_notification.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GatewayTrustFilterTest {
    @Test
    void rejectsRequestsWithoutGatewaySecret() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/notifications/test");
        var response = new MockHttpServletResponse();
        new GatewayTrustFilter("gateway-secret").doFilter(request, response, new MockFilterChain());
        assertEquals(403, response.getStatus());
    }

    @Test
    void rejectsRequestsWhenGatewaySecretIsNotConfigured() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/notifications/test");
        request.addHeader("X-Internal-Gateway-Secret", "any-value");
        var response = new MockHttpServletResponse();
        new GatewayTrustFilter("").doFilter(request, response, new MockFilterChain());
        assertEquals(403, response.getStatus());
    }

    @Test
    void rejectsIncorrectGatewaySecretAndForgedIdentityHeaders() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/notifications/test");
        request.addHeader("X-User-Role", "ADMIN");
        request.addHeader("X-Internal-Gateway-Secret", "wrong-secret");
        var response = new MockHttpServletResponse();
        new GatewayTrustFilter("gateway-secret").doFilter(request, response, new MockFilterChain());
        assertEquals(403, response.getStatus());
    }

    @Test
    void allowsTrustedGatewayRequest() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/notifications/test");
        request.addHeader("X-Internal-Gateway-Secret", "gateway-secret");
        var response = new MockHttpServletResponse();
        new GatewayTrustFilter("gateway-secret").doFilter(request, response, new MockFilterChain());
        assertEquals(200, response.getStatus());
    }

    @Test
    void allowsMinimalHealthAndPrometheusProbesWithoutSecret() throws Exception {
        for (String path : new String[]{
                "/actuator/health",
                "/actuator/health/liveness",
                "/actuator/health/readiness",
                "/actuator/prometheus"
        }) {
            var request = new MockHttpServletRequest("GET", path);
            var response = new MockHttpServletResponse();
            new GatewayTrustFilter("gateway-secret").doFilter(request, response, new MockFilterChain());
            assertEquals(200, response.getStatus(), path);
        }
    }

    @Test
    void doesNotExemptNonGetHealthRequestsOrMetricsEndpoint() throws Exception {
        for (var request : new MockHttpServletRequest[]{
                new MockHttpServletRequest("POST", "/actuator/health"),
                new MockHttpServletRequest("GET", "/actuator/metrics")
        }) {
            var response = new MockHttpServletResponse();
            new GatewayTrustFilter("gateway-secret").doFilter(request, response, new MockFilterChain());
            assertEquals(403, response.getStatus());
        }
    }
}
