package com.tomato.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.dto.RateLimitResult;
import com.tomato.entity.Role;
import com.tomato.service.RateLimitService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class RateLimitFilterTest {

    private RateLimitService rateLimitService;
    private ObjectMapper objectMapper;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        rateLimitService = mock(RateLimitService.class);
        when(rateLimitService.isEnabled()).thenReturn(true);
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        filter = new RateLimitFilter(rateLimitService, objectMapper);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returns429WithBucketHeadersAndStandardErrorWhenExceeded() throws Exception {
        when(rateLimitService.check("POST", "/auth/login", "ip:203.0.113.5"))
                .thenReturn(new RateLimitResult("auth", false, 20, 0, 6));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/auth/login");
        request.setRemoteAddr("203.0.113.5");
        // Spoofed X-Forwarded-For must be ignored by the filter itself.
        request.addHeader("X-Forwarded-For", "198.51.100.99");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("X-RateLimit-Bucket")).isEqualTo("auth");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("20");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(response.getHeader("Retry-After")).isEqualTo("6");
        assertThat(chain.getRequest()).isNull();

        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertThat(body.path("status").asInt()).isEqualTo(429);
        assertThat(body.path("error").asText()).isEqualTo("Too Many Requests");
        assertThat(body.path("message").asText()).contains("auth");
        assertThat(body.has("timestamp")).isFalse();
        assertThat(body.has("path")).isFalse();
        verify(rateLimitService).check("POST", "/auth/login", "ip:203.0.113.5");
    }

    @Test
    void usesAuthenticatedUserIdAndSetsBucketHeadersWhenAllowed() throws Exception {
        UUID userId = UUID.randomUUID();
        var user = new AuthenticatedUser(userId, Role.CUSTOMER);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of()));

        when(rateLimitService.check("POST", "/api/orders", "user:" + userId))
                .thenReturn(new RateLimitResult("orders", true, 20, 19, 0));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-RateLimit-Bucket")).isEqualTo("orders");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("20");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("19");
        assertThat(chain.getRequest()).isNotNull();
        verify(rateLimitService).check("POST", "/api/orders", "user:" + userId);
    }

    @Test
    void exemptPathsBypassRateLimiter() throws Exception {
        for (String path : List.of(
                "/",
                "/health",
                "/docs",
                "/swagger-ui/index.html",
                "/v3/api-docs",
                "/openapi.yaml",
                "/api/payments/webhook",
                "/api/eval/actors")) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();

            filter.doFilter(request, response, chain);

            assertThat(chain.getRequest()).isNotNull();
        }
        verify(rateLimitService, never()).check(anyString(), anyString(), anyString());
    }
}
