package com.tomato.service;

import com.tomato.dto.SeedActorsRequest;
import com.tomato.dto.SeedActorsResponse;
import com.tomato.dto.SeededActor;
import com.tomato.dto.SeededRider;
import com.tomato.entity.Restaurant;
import com.tomato.entity.Rider;
import com.tomato.entity.Role;
import com.tomato.entity.User;
import com.tomato.repository.RestaurantRepository;
import com.tomato.repository.RiderRepository;
import com.tomato.repository.UserRepository;
import com.tomato.security.JwtService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ActorSeedService {

    private static final int DEFAULT_RIDER_CAPACITY = 2;
    private static final double MAX_COORDINATE_OFFSET_DEGREES = 0.005;

    private final UserRepository userRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public ActorSeedService(
            UserRepository userRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService) {
        this.userRepository = userRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public SeedActorsResponse seedActors(SeedActorsRequest request) {
        int capacity = request.riderCapacity() != null ? request.riderCapacity() : DEFAULT_RIDER_CAPACITY;
        String sharedPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
        Instant now = Instant.now();

        List<SeededRider> riders = createRiders(request.riders(), capacity, sharedPasswordHash, now);
        List<SeededActor> restaurants = createRestaurants(
                request.restaurants(), request.near().lat(), request.near().lng(), sharedPasswordHash, now);
        List<SeededActor> customers = createCustomers(request.customers(), sharedPasswordHash, now);

        return new SeedActorsResponse(riders, restaurants, customers);
    }

    private List<SeededRider> createRiders(int count, int capacity, String passwordHash, Instant createdAt) {
        List<User> users = new ArrayList<>(count);
        List<Rider> riderEntities = new ArrayList<>(count);
        List<SeededRider> riders = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID id = UUID.randomUUID();
            users.add(new User(
                    id, Role.RIDER, generateSeedEmail("rider", id), "Seed Rider " + (i + 1), passwordHash, createdAt));
            riderEntities.add(new Rider(id, capacity, createdAt));
            riders.add(new SeededRider(id, jwtService.generateToken(id, Role.RIDER), capacity));
        }
        userRepository.saveAll(users);
        riderRepository.saveAll(riderEntities);
        return riders;
    }

    private List<SeededActor> createRestaurants(
            int count, double baseLat, double baseLng, String passwordHash, Instant createdAt) {
        List<User> users = new ArrayList<>(count);
        List<Restaurant> restaurantEntities = new ArrayList<>(count);
        List<SeededActor> restaurants = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID id = UUID.randomUUID();
            String name = "Seed Restaurant " + (i + 1);
            users.add(new User(id, Role.RESTAURANT, generateSeedEmail("restaurant", id), name, passwordHash, createdAt));

            double lat = clamp(baseLat + randomCoordinateOffset(), -90.0, 90.0);
            double lng = clamp(baseLng + randomCoordinateOffset(), -180.0, 180.0);
            restaurantEntities.add(new Restaurant(id, name, lat, lng));
            restaurants.add(new SeededActor(id, jwtService.generateToken(id, Role.RESTAURANT)));
        }
        userRepository.saveAll(users);
        restaurantRepository.saveAll(restaurantEntities);
        return restaurants;
    }

    private List<SeededActor> createCustomers(int count, String passwordHash, Instant createdAt) {
        List<User> users = new ArrayList<>(count);
        List<SeededActor> customers = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID id = UUID.randomUUID();
            users.add(new User(
                    id, Role.CUSTOMER, generateSeedEmail("customer", id), "Seed Customer " + (i + 1), passwordHash, createdAt));
            customers.add(new SeededActor(id, jwtService.generateToken(id, Role.CUSTOMER)));
        }
        userRepository.saveAll(users);
        return customers;
    }

    private static String generateSeedEmail(String actorType, UUID id) {
        return "seed-" + actorType + "-" + id + "@seed.tomato.local";
    }

    private static double randomCoordinateOffset() {
        return (ThreadLocalRandom.current().nextDouble() * 2.0 - 1.0) * MAX_COORDINATE_OFFSET_DEGREES;
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
