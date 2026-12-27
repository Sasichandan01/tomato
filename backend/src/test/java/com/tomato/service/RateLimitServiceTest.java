package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.dto.RateLimitBucket;
import com.tomato.dto.RateLimitResult;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class RateLimitServiceTest {

    private static final Instant FIXED_NOW = Instant.ofEpochMilli(1_700_000_000_000L);

    private StringRedisTemplate redis;
    private RateLimitService service;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        service = new RateLimitService(
                redis,
                true,
                new RateLimitBucket("auth", 20, 10, 60),
                new RateLimitBucket("orders", 20, 10, 60),
                new RateLimitBucket("location", 30, 20, 60),
                new RateLimitBucket("api", 120, 240, 60),
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void routesEndpointsToExpectedBuckets() {
        assertThat(service.resolveBucket("POST", "/auth/login").name()).isEqualTo("auth");
        assertThat(service.resolveBucket("POST", "/auth/register").name()).isEqualTo("auth");
        assertThat(service.resolveBucket("GET", "/auth/me").name()).isEqualTo("api");
        assertThat(service.resolveBucket("POST", "/api/orders").name()).isEqualTo("orders");
        assertThat(service.resolveBucket("GET", "/api/orders/123").name()).isEqualTo("api");
        assertThat(service.resolveBucket("POST", "/api/riders/abc-123/location").name()).isEqualTo("location");
        assertThat(service.resolveBucket("GET", "/api/riders/abc-123/offers").name()).isEqualTo("api");
        assertThat(service.resolveBucket("POST", "/api/support/ask").name()).isEqualTo("api");
    }

    @SuppressWarnings("unchecked")
    @Test
    void allowsRequestWhenTokenAvailable() {
        when(redis.execute(
                        any(RedisScript.class),
                        eq(List.of("ratelimit:tb:orders:user:1")),
                        eq("20"),
                        eq("10"),
                        eq("60000"),
                        eq("1700000000000")))
                .thenReturn(List.of(1L, 19L, 0L));

        RateLimitResult result = service.check("POST", "/api/orders", "user:1");

        assertThat(result.bucket()).isEqualTo("orders");
        assertThat(result.allowed()).isTrue();
        assertThat(result.limit()).isEqualTo(20);
        assertThat(result.remaining()).isEqualTo(19);
        assertThat(result.retryAfterSeconds()).isZero();
    }

    @SuppressWarnings("unchecked")
    @Test
    void rejectsRequestWhenBucketEmptyWithRetryAfter() {
        when(redis.execute(
                        any(RedisScript.class),
                        eq(List.of("ratelimit:tb:auth:ip:1.2.3.4")),
                        eq("20"),
                        eq("10"),
                        eq("60000"),
                        eq("1700000000000")))
                .thenReturn(List.of(0L, 0L, 6L));

        RateLimitResult result = service.check("POST", "/auth/login", "ip:1.2.3.4");

        assertThat(result.bucket()).isEqualTo("auth");
        assertThat(result.allowed()).isFalse();
        assertThat(result.limit()).isEqualTo(20);
        assertThat(result.remaining()).isZero();
        assertThat(result.retryAfterSeconds()).isEqualTo(6L);
    }

    @Test
    void disabledServiceAlwaysAllowsWithoutTouchingRedis() {
        RateLimitService disabled = new RateLimitService(
                redis,
                false,
                new RateLimitBucket("auth", 20, 10, 60),
                new RateLimitBucket("orders", 20, 10, 60),
                new RateLimitBucket("location", 30, 20, 60),
                new RateLimitBucket("api", 120, 240, 60),
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        RateLimitResult result = disabled.check("POST", "/api/orders", "user:1");

        assertThat(result.allowed()).isTrue();
        assertThat(result.bucket()).isEqualTo("orders");
        assertThat(result.remaining()).isEqualTo(20);
        verifyNoInteractions(redis);
    }

    @SuppressWarnings("unchecked")
    @Test
    void redisFailureFailsOpen() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Redis down"));

        RateLimitResult result = service.check("GET", "/api/orders/1", "user:1");

        assertThat(result.allowed()).isTrue();
        assertThat(result.bucket()).isEqualTo("api");
        assertThat(result.remaining()).isEqualTo(120);
    }
}
