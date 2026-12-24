package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.dto.RateLimitBucket;
import com.tomato.dto.RateLimitResult;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class RateLimitRedisIntegrationTest {

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    @AfterEach
    void tearDown() {
        connectionFactory.destroy();
    }

    @Test
    void tokenBucketAllowsBurstBlocksWhenEmptyAndRefillsSmoothly() {
        MutableClock clock = new MutableClock(Instant.ofEpochMilli(1_700_000_000_000L));
        // capacity 2, refills 1 token every 10 seconds
        RateLimitService service = new RateLimitService(
                redisTemplate,
                true,
                new RateLimitBucket("auth", 2, 1, 10),
                new RateLimitBucket("orders", 2, 1, 10),
                new RateLimitBucket("location", 3, 1, 10),
                new RateLimitBucket("api", 5, 1, 10),
                clock);

        RateLimitResult first = service.check("POST", "/api/orders", "user:burst");
        RateLimitResult second = service.check("POST", "/api/orders", "user:burst");
        RateLimitResult third = service.check("POST", "/api/orders", "user:burst");

        assertThat(first.allowed()).isTrue();
        assertThat(first.remaining()).isEqualTo(1);
        assertThat(second.allowed()).isTrue();
        assertThat(second.remaining()).isZero();
        assertThat(third.allowed()).isFalse();
        assertThat(third.retryAfterSeconds()).isEqualTo(10L);

        // Halfway to the next token (5s elapsed): still empty, Retry-After drops to 5s.
        clock.advanceMillis(5_000L);
        RateLimitResult halfWay = service.check("POST", "/api/orders", "user:burst");
        assertThat(halfWay.allowed()).isFalse();
        assertThat(halfWay.retryAfterSeconds()).isEqualTo(5L);

        // Separate bucket for the same user is unaffected.
        RateLimitResult location = service.check("POST", "/api/riders/1/location", "user:burst");
        assertThat(location.allowed()).isTrue();
        assertThat(location.bucket()).isEqualTo("location");

        // Full 10s elapsed: 1 token refilled smoothly.
        clock.advanceMillis(5_000L);
        RateLimitResult refilled = service.check("POST", "/api/orders", "user:burst");
        assertThat(refilled.allowed()).isTrue();
        assertThat(refilled.remaining()).isZero();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant start) {
            this.current = new AtomicReference<>(start);
        }

        void advanceMillis(long millis) {
            current.updateAndGet(now -> now.plusMillis(millis));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
