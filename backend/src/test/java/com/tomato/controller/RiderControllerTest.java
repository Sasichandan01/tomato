package com.tomato.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.RiderLocationResponse;
import com.tomato.entity.Role;
import com.tomato.exception.ApiException;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.RiderLocationService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = RiderController.class)
@Import({
    SecurityConfig.class,
    JwtAuthenticationFilter.class,
    JwtService.class,
    GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.jwt.expiration-minutes=60"
})
class RiderControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private RiderLocationService riderLocationService;

    @Test
    void updateLocationRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/riders/" + UUID.randomUUID() + "/location")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void updateLocationPropagates403ForWrongRiderOrCustomer() throws Exception {
        UUID targetRiderId = UUID.randomUUID();
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        when(riderLocationService.updateLocation(
                        eq(targetRiderId), eq(12.9716), eq(77.5946), any(AuthenticatedUser.class)))
                .thenThrow(new ApiException(HttpStatus.FORBIDDEN, "Only the rider or an admin can update this location"));

        mockMvc.perform(post("/api/riders/" + targetRiderId + "/location")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void updateLocationRejectsMissingCoordinates() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.generateToken(riderId, Role.RIDER);

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.fieldErrors.lat").exists())
                .andExpect(jsonPath("$.fieldErrors.lng").exists());
    }

    @Test
    void updateLocationRejectsOutOfRangeCoordinates() throws Exception {
        UUID riderId = UUID.randomUUID();
        String token = jwtService.generateToken(riderId, Role.RIDER);

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 91.0, "lng": -181.0}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.fieldErrors.lat").exists())
                .andExpect(jsonPath("$.fieldErrors.lng").exists());
    }

    @Test
    void updateLocationRejectsMalformedUuid() throws Exception {
        String token = jwtService.generateToken(UUID.randomUUID(), Role.RIDER);

        mockMvc.perform(post("/api/riders/not-a-uuid/location")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void updateLocationReturns200WithUpdatedCoordinates() throws Exception {
        UUID riderId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-23T18:00:00Z");
        String token = jwtService.generateToken(riderId, Role.RIDER);

        when(riderLocationService.updateLocation(
                        eq(riderId), eq(12.9716), eq(77.5946), any(AuthenticatedUser.class)))
                .thenReturn(new RiderLocationResponse(riderId, 12.9716, 77.5946, now));

        mockMvc.perform(post("/api/riders/" + riderId + "/location")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"lat": 12.9716, "lng": 77.5946}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riderId").value(riderId.toString()))
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946))
                .andExpect(jsonPath("$.updatedAt").value("2026-12-23T18:00:00Z"));
    }
}
