package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.dto.NearbyRider;
import com.tomato.dto.RiderLocationResponse;
import com.tomato.dto.RiderLocationSnapshot;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.repository.RiderRepository;
import com.tomato.security.AuthenticatedUser;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class RiderLocationServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-23T18:00:00Z");

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private GeoOperations<String, String> geoOperations;

    @Mock
    private HashOperations<String, Object, Object> hashOperations;

    @Mock
    private RiderRepository riderRepository;

    private RiderLocationService service;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForGeo()).thenReturn(geoOperations);
        lenient().when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        service = new RiderLocationService(
                redisTemplate,
                riderRepository,
                60,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
    }

    @Test
    void riderUpdatesOwnLocationWritesLngLatOrderAndSkipsDbCheck() {
        UUID riderId = UUID.randomUUID();
        AuthenticatedUser actor = new AuthenticatedUser(riderId, Role.RIDER);

        RiderLocationResponse response = service.updateLocation(riderId, 12.9716, 77.5946, actor);

        assertThat(response.riderId()).isEqualTo(riderId);
        assertThat(response.lat()).isEqualTo(12.9716);
        assertThat(response.lng()).isEqualTo(77.5946);
        assertThat(response.updatedAt()).isEqualTo(FIXED_NOW);

        ArgumentCaptor<Point> pointCaptor = ArgumentCaptor.forClass(Point.class);
        verify(geoOperations).add(eq(RiderLocationService.GEO_KEY), pointCaptor.capture(), eq(riderId.toString()));
        // Redis GEO stores longitude in X and latitude in Y.
        assertThat(pointCaptor.getValue().getX()).isEqualTo(77.5946);
        assertThat(pointCaptor.getValue().getY()).isEqualTo(12.9716);

        verify(hashOperations).put(
                RiderLocationService.LAST_SEEN_KEY,
                riderId.toString(),
                Long.toString(FIXED_NOW.toEpochMilli()));
        verifyNoInteractions(riderRepository);
    }

    @Test
    void adminUpdatesExistingRiderChecksDbAndWritesToRedis() {
        UUID riderId = UUID.randomUUID();
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN);
        when(riderRepository.existsById(riderId)).thenReturn(true);

        RiderLocationResponse response = service.updateLocation(riderId, 12.9352, 77.6245, admin);

        assertThat(response.riderId()).isEqualTo(riderId);
        verify(riderRepository).existsById(riderId);
        verify(geoOperations).add(eq(RiderLocationService.GEO_KEY), any(Point.class), eq(riderId.toString()));
        verify(hashOperations).put(
                RiderLocationService.LAST_SEEN_KEY,
                riderId.toString(),
                Long.toString(FIXED_NOW.toEpochMilli()));
    }

    @Test
    void adminUpdatingMissingRiderThrows404AndSkipsRedis() {
        UUID riderId = UUID.randomUUID();
        AuthenticatedUser admin = new AuthenticatedUser(UUID.randomUUID(), Role.ADMIN);
        when(riderRepository.existsById(riderId)).thenReturn(false);

        assertThatThrownBy(() -> service.updateLocation(riderId, 12.9352, 77.6245, admin))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);

        verify(geoOperations, never()).add(any(), any(Point.class), any());
        verify(hashOperations, never()).put(any(), any(), any());
    }

    @Test
    void otherRiderCustomerAndRestaurantGet403WithoutTouchingDbOrRedis() {
        UUID targetRiderId = UUID.randomUUID();
        List<AuthenticatedUser> forbiddenActors = List.of(
                new AuthenticatedUser(UUID.randomUUID(), Role.RIDER),
                new AuthenticatedUser(targetRiderId, Role.CUSTOMER),
                new AuthenticatedUser(targetRiderId, Role.RESTAURANT));

        for (AuthenticatedUser actor : forbiddenActors) {
            assertThatThrownBy(() -> service.updateLocation(targetRiderId, 12.9716, 77.5946, actor))
                    .isInstanceOf(ApiException.class)
                    .extracting(ex -> ((ApiException) ex).getStatus())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }

        verifyNoInteractions(riderRepository, geoOperations, hashOperations);
    }

    @Test
    void findNearbyOnlineRidersFiltersOfflineAndMissingThenAppliesLimitInDistanceOrder() {
        UUID offlineNearest = UUID.randomUUID();
        UUID missingLastSeen = UUID.randomUUID();
        UUID onlineCloser = UUID.randomUUID();
        UUID onlineFarther = UUID.randomUUID();
        UUID onlineBeyondLimit = UUID.randomUUID();

        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = new GeoResults<>(List.of(
                geoResult(offlineNearest, 77.5950, 12.9720, 0.2),
                geoResult(missingLastSeen, 77.5960, 12.9730, 0.4),
                geoResult(onlineCloser, 77.5970, 12.9740, 0.8),
                geoResult(onlineFarther, 77.6000, 12.9780, 1.5),
                geoResult(onlineBeyondLimit, 77.6100, 12.9850, 2.3)));

        when(geoOperations.search(
                        eq(RiderLocationService.GEO_KEY),
                        any(GeoReference.class),
                        eq(new Distance(5.0, Metrics.KILOMETERS)),
                        any(RedisGeoCommands.GeoSearchCommandArgs.class)))
                .thenReturn(geoResults);

        long now = FIXED_NOW.toEpochMilli();
        when(hashOperations.multiGet(
                        eq(RiderLocationService.LAST_SEEN_KEY),
                        eq(List.of(
                                offlineNearest.toString(),
                                missingLastSeen.toString(),
                                onlineCloser.toString(),
                                onlineFarther.toString(),
                                onlineBeyondLimit.toString()))))
                .thenReturn(Arrays.asList(
                        Long.toString(now - 60_001L), // 60.001 s ago -> offline
                        null,                          // missing -> excluded
                        Long.toString(now - 60_000L), // exactly 60 s ago -> online
                        Long.toString(now - 10_000L), // 10 s ago -> online
                        Long.toString(now - 5_000L))); // online, excluded only by limit=2

        List<NearbyRider> result = service.findNearbyOnlineRiders(12.9716, 77.5946, 5.0, 2);

        assertThat(result).hasSize(2);
        assertThat(result.get(0)).isEqualTo(new NearbyRider(
                onlineCloser, 12.9740, 77.5970, 0.8, Instant.ofEpochMilli(now - 60_000L)));
        assertThat(result.get(1)).isEqualTo(new NearbyRider(
                onlineFarther, 12.9780, 77.6000, 1.5, Instant.ofEpochMilli(now - 10_000L)));

        // Verify GEOSEARCH used ascending sort, distance+coords, and NO Redis-side limit.
        ArgumentCaptor<RedisGeoCommands.GeoSearchCommandArgs> argsCaptor =
                ArgumentCaptor.forClass(RedisGeoCommands.GeoSearchCommandArgs.class);
        verify(geoOperations).search(
                eq(RiderLocationService.GEO_KEY),
                any(GeoReference.class),
                any(Distance.class),
                argsCaptor.capture());
        assertThat(argsCaptor.getValue().getLimit()).isNull();
        assertThat(argsCaptor.getValue().hasFlags()).isTrue();
    }

    @Test
    void findNearbyOnlineRidersReturnsEmptyOnNonPositiveInputs() {
        assertThat(service.findNearbyOnlineRiders(12.9716, 77.5946, 0, 5)).isEmpty();
        assertThat(service.findNearbyOnlineRiders(12.9716, 77.5946, 5, 0)).isEmpty();
        verifyNoInteractions(geoOperations, hashOperations);
    }

    @Test
    void getRiderLocationReturnsOnlineAndOfflineStatesAndEmptyWhenMissing() {
        UUID onlineId = UUID.randomUUID();
        UUID offlineId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();

        long now = FIXED_NOW.toEpochMilli();
        when(geoOperations.position(RiderLocationService.GEO_KEY, onlineId.toString()))
                .thenReturn(List.of(new Point(77.5946, 12.9716)));
        when(hashOperations.get(RiderLocationService.LAST_SEEN_KEY, onlineId.toString()))
                .thenReturn(Long.toString(now - 5_000L));

        when(geoOperations.position(RiderLocationService.GEO_KEY, offlineId.toString()))
                .thenReturn(List.of(new Point(77.6000, 12.9800)));
        when(hashOperations.get(RiderLocationService.LAST_SEEN_KEY, offlineId.toString()))
                .thenReturn(Long.toString(now - 61_000L));

        when(geoOperations.position(RiderLocationService.GEO_KEY, missingId.toString()))
                .thenReturn(Arrays.asList((Point) null));

        Optional<RiderLocationSnapshot> online = service.getRiderLocation(onlineId);
        Optional<RiderLocationSnapshot> offline = service.getRiderLocation(offlineId);
        Optional<RiderLocationSnapshot> missing = service.getRiderLocation(missingId);

        assertThat(online).contains(new RiderLocationSnapshot(
                onlineId, 12.9716, 77.5946, Instant.ofEpochMilli(now - 5_000L), true));
        assertThat(offline).contains(new RiderLocationSnapshot(
                offlineId, 12.9800, 77.6000, Instant.ofEpochMilli(now - 61_000L), false));
        assertThat(missing).isEmpty();
    }

    private static GeoResult<RedisGeoCommands.GeoLocation<String>> geoResult(
            UUID riderId, double lng, double lat, double distanceKm) {
        return new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>(riderId.toString(), new Point(lng, lat)),
                new Distance(distanceKm, Metrics.KILOMETERS));
    }
}
