package com.tomato.controller;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.SeedActorsRequest;
import com.tomato.dto.SeedActorsResponse;
import com.tomato.dto.SeededActor;
import com.tomato.dto.SeededRider;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.ActorSeedService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ActorSeedController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtService.class, GlobalExceptionHandler.class})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.eval.actors-enabled=true"
})
class ActorSeedControllerEnabledTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ActorSeedService actorSeedService;

    @Test
    void returnsExpectedActorsPayloadWhenEnabled() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();

        when(actorSeedService.seedActors(any(SeedActorsRequest.class)))
                .thenReturn(new SeedActorsResponse(
                        List.of(new SeededRider(riderId, "rider-jwt", 2)),
                        List.of(new SeededActor(restId, "rest-jwt")),
                        List.of(new SeededActor(custId, "cust-jwt"))
                ));

        String body = """
                {
                  "riders": 1,
                  "restaurants": 1,
                  "customers": 1,
                  "near": {"lat": 12.9716, "lng": 77.5946},
                  "rider_capacity": 2
                }
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("access_token=cust-jwt")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/")))
                .andExpect(jsonPath("$.riders[0].id").value(riderId.toString()))
                .andExpect(jsonPath("$.riders[0].token").value("rider-jwt"))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants[0].id").value(restId.toString()))
                .andExpect(jsonPath("$.restaurants[0].token").value("rest-jwt"))
                .andExpect(jsonPath("$.customers[0].id").value(custId.toString()))
                .andExpect(jsonPath("$.customers[0].token").value("cust-jwt"));
    }

    @Test
    void fallsBackToRestaurantThenRiderTokenForCookieWhenNoCustomers() throws Exception {
        UUID restId = UUID.randomUUID();
        when(actorSeedService.seedActors(any(SeedActorsRequest.class)))
                .thenReturn(new SeedActorsResponse(
                        List.of(new SeededRider(UUID.randomUUID(), "rider-jwt", 2)),
                        List.of(new SeededActor(restId, "rest-jwt")),
                        List.of()
                ));

        String body = """
                {
                  "riders": 1,
                  "restaurants": 1,
                  "customers": 0,
                  "near": {"lat": 12.9716, "lng": 77.5946},
                  "rider_capacity": 2
                }
                """;

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("access_token=rest-jwt")));
    }
}
