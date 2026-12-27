package com.tomato.service;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.RiderLocationResponse;
import com.tomato.dto.RiderLocationSnapshot;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.RiderRepository;
import com.tomato.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Stores live rider coordinates in Redis GEO ({@value #GEO_KEY}) and heartbeat timestamps in
 * Redis hash ({@value #LAST_SEEN_KEY}) so 5 s GPS pings never write a row per ping to PostgreSQL.
 * Riders silent longer than the offline threshold (default 60 s) are filtered out during lookup.
 */
@Service
public class RiderLocationService {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:last_seen";

    private static final DefaultRedisScript<Long> UPDATE_LOCATION_SCRIPT = buildUpdateLocationScript();

    private final StringRedisTemplate redisTemplate;
    private final RiderRepository riderRepository;
    private final TrackingEventPublisher trackingEventPublisher;
    private final long offlineThresholdMillis;
    private final Clock clock;

    @Autowired
    public RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            TrackingEventPublisher trackingEventPublisher,
            @Value("${app.rider.offline-threshold-seconds:60}") long offlineThresholdSeconds) {
        this(redisTemplate, riderRepository, trackingEventPublisher, offlineThresholdSeconds, Clock.systemUTC());
    }

    RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            long offlineThresholdSeconds,
            Clock clock) {
        this(redisTemplate, riderRepository, null, offlineThresholdSeconds, clock);
    }

    RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            TrackingEventPublisher trackingEventPublisher,
            long offlineThresholdSeconds,
            Clock clock) {
        if (offlineThresholdSeconds <= 0) {
            throw new IllegalStateException("app.rider.offline-threshold-seconds must be positive");
        }
        this.redisTemplate = redisTemplate;
        this.riderRepository = riderRepository;
        this.trackingEventPublisher = trackingEventPublisher;
        this.offlineThresholdMillis = offlineThresholdSeconds * 1000L;
        this.clock = clock;
    }

    public RiderLocationResponse updateLocation(UUID riderId, double lat, double lng, AuthenticatedUser actor) {
        boolean isOwnerRider = actor.role() == Role.RIDER && actor.id().equals(riderId);
        boolean isAdmin = actor.role() == Role.ADMIN;
        if (!isOwnerRider && !isAdmin) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Only the rider or an admin can update this location");
        }

        // Skip Postgres on the hot 5 s ping path when the authenticated rider pings themselves
        // (their JWT proves they exist). Verify existence only when an admin updates on their behalf.
        if (isAdmin && !riderRepository.existsById(riderId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "Rider not found");
        }

        Instant now = clock.instant();
        String member = riderId.toString();

        // Atomically write Redis GEO (longitude first, latitude second) and last_seen timestamp.
        redisTemplate.execute(
                UPDATE_LOCATION_SCRIPT,
                List.of(GEO_KEY, LAST_SEEN_KEY),
                Double.toString(lng),
                Double.toString(lat),
                member,
                Long.toString(now.toEpochMilli()));

        if (trackingEventPublisher != null) {
            trackingEventPublisher.publishRiderLocation(riderId, lat, lng, now);
        }

        return new RiderLocationResponse(riderId, lat, lng, now);
    }

    public List<NearbyRider> findNearbyOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        if (radiusKm <= 0 || limit <= 0) {
            return List.of();
        }

        GeoReference<String> reference = GeoReference.fromCoordinate(lng, lat);
        Distance radius = new Distance(radiusKm, Metrics.KILOMETERS);
        RedisGeoCommands.GeoSearchCommandArgs args = RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                .includeDistance()
                .includeCoordinates()
                .sortAscending();

        // Omit .limit(limit) in Redis so offline riders near the center do not hide
        // online riders farther away within radiusKm.
        GeoResults<RedisGeoCommands.GeoLocation<String>> results =
                redisTemplate.opsForGeo().search(GEO_KEY, reference, radius, args);
        if (results == null || results.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> entries = results.getContent();
        List<Object> memberIds = new ArrayList<>(entries.size());
        for (GeoResult<RedisGeoCommands.GeoLocation<String>> entry : entries) {
            memberIds.add(entry.getContent().getName());
        }

        List<Object> lastSeenValues = redisTemplate.opsForHash().multiGet(LAST_SEEN_KEY, memberIds);
        long nowMillis = clock.millis();

        List<NearbyRider> onlineRiders = new ArrayList<>(Math.min(limit, entries.size()));
        for (int i = 0; i < entries.size() && onlineRiders.size() < limit; i++) {
            Long lastSeenMillis = parseEpochMillis(
                    lastSeenValues != null && i < lastSeenValues.size() ? lastSeenValues.get(i) : null);
            if (lastSeenMillis == null || !isOnline(lastSeenMillis, nowMillis)) {
                continue;
            }

            GeoResult<RedisGeoCommands.GeoLocation<String>> entry = entries.get(i);
            RedisGeoCommands.GeoLocation<String> location = entry.getContent();
            Point point = location.getPoint();
            Distance distance = entry.getDistance();
            if (point == null || distance == null) {
                continue;
            }

            UUID riderId = parseUuid(location.getName());
            if (riderId == null) {
                continue;
            }

            onlineRiders.add(new NearbyRider(
                    riderId,
                    point.getY(),
                    point.getX(),
                    distance.getValue(),
                    Instant.ofEpochMilli(lastSeenMillis)));
        }

        return onlineRiders;
    }

    public Optional<RiderLocationSnapshot> getRiderLocation(UUID riderId) {
        String member = riderId.toString();
        List<Point> positions = redisTemplate.opsForGeo().position(GEO_KEY, member);
        if (positions == null || positions.isEmpty() || positions.getFirst() == null) {
            return Optional.empty();
        }

        Point point = positions.getFirst();
        Long lastSeenMillis = parseEpochMillis(redisTemplate.opsForHash().get(LAST_SEEN_KEY, member));
        Instant lastSeenAt = lastSeenMillis != null ? Instant.ofEpochMilli(lastSeenMillis) : null;
        boolean online = lastSeenMillis != null && isOnline(lastSeenMillis, clock.millis());

        return Optional.of(new RiderLocationSnapshot(riderId, point.getY(), point.getX(), lastSeenAt, online));
    }

    private boolean isOnline(long lastSeenMillis, long nowMillis) {
        return (nowMillis - lastSeenMillis) <= offlineThresholdMillis;
    }

    private static Long parseEpochMillis(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(raw.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static UUID parseUuid(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static DefaultRedisScript<Long> buildUpdateLocationScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setResultType(Long.class);
        script.setScriptText("""
                redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], ARGV[3])
                redis.call('HSET', KEYS[2], ARGV[3], ARGV[4])
                return 1
                """);
        return script;
    }
}
