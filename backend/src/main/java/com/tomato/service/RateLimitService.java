package com.tomato.service;

import com.tomato.dto.RateLimitBucket;
import com.tomato.dto.RateLimitResult;
import java.time.Clock;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Bucket4j-style token bucket rate limiter backed by Redis + an atomic Lua script.
 *
 * Each bucket has:
 * - capacity: maximum burst tokens allowed at once
 * - refillTokens / refillPeriodSeconds: smooth continuous refill rate
 *
 * Buckets are sized for a city handling ~50,000 orders/day (~35 orders/min avg,
 * ~350 orders/min at 10x peak hour across all customers) with separate protection
 * for auth, order creation, rider GPS pings, and general API traffic.
 *
 * Fails open if Redis is temporarily unreachable.
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final Pattern RIDER_LOCATION_PATH = Pattern.compile("^/api/riders/[^/]+/location$");

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> TOKEN_BUCKET_SCRIPT = buildScript();

    private final StringRedisTemplate redisTemplate;
    private final boolean enabled;
    private final RateLimitBucket authBucket;
    private final RateLimitBucket ordersBucket;
    private final RateLimitBucket locationBucket;
    private final RateLimitBucket apiBucket;
    private final Clock clock;

    @Autowired
    public RateLimitService(
            StringRedisTemplate redisTemplate,
            @Value("${app.rate-limit.enabled:true}") boolean enabled,
            @Value("${app.rate-limit.auth.capacity:40}") int authCapacity,
            @Value("${app.rate-limit.auth.refill-tokens:20}") int authRefillTokens,
            @Value("${app.rate-limit.auth.refill-period-seconds:60}") long authRefillPeriodSeconds,
            @Value("${app.rate-limit.orders.capacity:150}") int ordersCapacity,
            @Value("${app.rate-limit.orders.refill-tokens:180}") int ordersRefillTokens,
            @Value("${app.rate-limit.orders.refill-period-seconds:60}") long ordersRefillPeriodSeconds,
            @Value("${app.rate-limit.location.capacity:60}") int locationCapacity,
            @Value("${app.rate-limit.location.refill-tokens:30}") int locationRefillTokens,
            @Value("${app.rate-limit.location.refill-period-seconds:60}") long locationRefillPeriodSeconds,
            @Value("${app.rate-limit.api.capacity:240}") int apiCapacity,
            @Value("${app.rate-limit.api.refill-tokens:480}") int apiRefillTokens,
            @Value("${app.rate-limit.api.refill-period-seconds:60}") long apiRefillPeriodSeconds) {
        this(
                redisTemplate,
                enabled,
                new RateLimitBucket("auth", authCapacity, authRefillTokens, authRefillPeriodSeconds),
                new RateLimitBucket("orders", ordersCapacity, ordersRefillTokens, ordersRefillPeriodSeconds),
                new RateLimitBucket("location", locationCapacity, locationRefillTokens, locationRefillPeriodSeconds),
                new RateLimitBucket("api", apiCapacity, apiRefillTokens, apiRefillPeriodSeconds),
                Clock.systemUTC());
    }

    RateLimitService(
            StringRedisTemplate redisTemplate,
            boolean enabled,
            RateLimitBucket authBucket,
            RateLimitBucket ordersBucket,
            RateLimitBucket locationBucket,
            RateLimitBucket apiBucket,
            Clock clock) {
        this.redisTemplate = redisTemplate;
        this.enabled = enabled;
        this.authBucket = authBucket;
        this.ordersBucket = ordersBucket;
        this.locationBucket = locationBucket;
        this.apiBucket = apiBucket;
        this.clock = clock;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public RateLimitBucket resolveBucket(String method, String path) {
        if (path.equals("/auth/login") || path.equals("/auth/register")) {
            return authBucket;
        }
        if ("POST".equalsIgnoreCase(method) && path.equals("/api/orders")) {
            return ordersBucket;
        }
        if ("POST".equalsIgnoreCase(method) && RIDER_LOCATION_PATH.matcher(path).matches()) {
            return locationBucket;
        }
        return apiBucket;
    }

    public RateLimitResult check(String method, String path, String clientKey) {
        RateLimitBucket bucket = resolveBucket(method, path);
        if (!enabled) {
            return new RateLimitResult(bucket.name(), true, bucket.capacity(), bucket.capacity(), 0);
        }

        String redisKey = "ratelimit:tb:" + bucket.name() + ":" + clientKey;
        long nowMs = clock.instant().toEpochMilli();
        try {
            @SuppressWarnings("unchecked")
            List<Object> rawResult = redisTemplate.execute(
                    TOKEN_BUCKET_SCRIPT,
                    List.of(redisKey),
                    String.valueOf(bucket.capacity()),
                    String.valueOf(bucket.refillTokens()),
                    String.valueOf(bucket.refillPeriodMillis()),
                    String.valueOf(nowMs));
            if (rawResult == null || rawResult.size() < 3) {
                return new RateLimitResult(bucket.name(), true, bucket.capacity(), bucket.capacity(), 0);
            }

            boolean allowed = toLong(rawResult.get(0)) == 1L;
            int remaining = (int) Math.max(0L, toLong(rawResult.get(1)));
            long retryAfterSeconds = allowed ? 0L : Math.max(1L, toLong(rawResult.get(2)));
            return new RateLimitResult(bucket.name(), allowed, bucket.capacity(), remaining, retryAfterSeconds);
        } catch (RuntimeException ex) {
            log.warn("Rate limiter Redis error for key {}, failing open: {}", redisKey, ex.getMessage());
            return new RateLimitResult(bucket.name(), true, bucket.capacity(), bucket.capacity(), 0);
        }
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString());
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> buildScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setResultType(List.class);
        script.setScriptText("""
                local key = KEYS[1]
                local capacity = tonumber(ARGV[1])
                local refill_tokens = tonumber(ARGV[2])
                local refill_period_ms = tonumber(ARGV[3])
                local now_ms = tonumber(ARGV[4])
                local refill_rate_per_ms = refill_tokens / refill_period_ms

                local state = redis.call('HMGET', key, 'tokens', 'last_refill_ms')
                local tokens = tonumber(state[1])
                local last_refill_ms = tonumber(state[2])

                if tokens == nil or last_refill_ms == nil then
                    tokens = capacity
                    last_refill_ms = now_ms
                else
                    local elapsed_ms = math.max(0, now_ms - last_refill_ms)
                    tokens = math.min(capacity, tokens + (elapsed_ms * refill_rate_per_ms))
                    last_refill_ms = now_ms
                end

                local allowed = 0
                local retry_after_seconds = 0
                if tokens >= 1 then
                    tokens = tokens - 1
                    allowed = 1
                else
                    local wait_ms = math.ceil((1 - tokens) / refill_rate_per_ms)
                    retry_after_seconds = math.max(1, math.ceil(wait_ms / 1000))
                end

                local ttl_ms = math.max(1000, math.ceil((capacity / refill_rate_per_ms) * 2))
                redis.call('HSET', key, 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))
                redis.call('PEXPIRE', key, ttl_ms)

                local remaining = math.max(0, math.floor(tokens))
                return {allowed, remaining, retry_after_seconds}
                """);
        return script;
    }
}
