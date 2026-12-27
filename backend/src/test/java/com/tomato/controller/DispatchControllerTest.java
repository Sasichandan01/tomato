package com.tomato.controller;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.SurgeStatusResponse;
import com.tomato.entity.Role;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.SurgeEvaluator;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = DispatchController.class)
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
class DispatchControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private SurgeEvaluator surgeEvaluator;

    @Test
    void getSurgeRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/dispatch/surge")
                        .param("lat", "12.9716")
                        .param("lng", "77.5946"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void getSurgeRejectsNonAdminWith403() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(get("/api/dispatch/surge")
                        .header("Authorization", "Bearer " + customerToken)
                        .param("lat", "12.9716")
                        .param("lng", "77.5946"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void getSurgeRejectsNonAdminWith403EvenWhenParamsMissing() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(get("/api/dispatch/surge")
                        .header("Authorization", "Bearer " + customerToken)
                        .param("lat", "12.9716"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403));
    }

    @Test
    void getSurgeRejectsMissingLngForAdminWith400() throws Exception {
        String adminToken = jwtService.generateToken(UUID.randomUUID(), Role.ADMIN);

        mockMvc.perform(get("/api/dispatch/surge")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("lat", "12.9716"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void getSurgeRejectsOutOfRangeCoordinates() throws Exception {
        String adminToken = jwtService.generateToken(UUID.randomUUID(), Role.ADMIN);

        mockMvc.perform(get("/api/dispatch/surge")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("lat", "91.0")
                        .param("lng", "-181.0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void getSurgeReturns200ForAdmin() throws Exception {
        String adminToken = jwtService.generateToken(UUID.randomUUID(), Role.ADMIN);
        when(surgeEvaluator.evaluate(12.9716, 77.5946))
                .thenReturn(new SurgeStatusResponse(12.9716, 77.5946, 6L, 3, 2.0, true, 8.0, 1.5, 1.0));

        mockMvc.perform(get("/api/dispatch/surge")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("lat", "12.9716")
                        .param("lng", "77.5946"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lat").value(12.9716))
                .andExpect(jsonPath("$.lng").value(77.5946))
                .andExpect(jsonPath("$.unassignedReadyOrders").value(6))
                .andExpect(jsonPath("$.onlineNearbyRiders").value(3))
                .andExpect(jsonPath("$.demandSupplyRatio").value(2.0))
                .andExpect(jsonPath("$.surging").value(true))
                .andExpect(jsonPath("$.activeSearchRadiusKm").value(8.0))
                .andExpect(jsonPath("$.surgeThreshold").value(1.5))
                .andExpect(jsonPath("$.loadPenaltyKm").value(1.0));
    }
}
