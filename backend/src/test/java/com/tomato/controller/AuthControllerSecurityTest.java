package com.tomato.controller;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.dto.AuthResponse;
import com.tomato.dto.LoginRequest;
import com.tomato.dto.RegisterRequest;
import com.tomato.dto.UserResponse;
import com.tomato.entity.Role;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.AuthenticatedUser;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import com.tomato.service.AuthService;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@WebMvcTest(controllers = {AuthController.class, AuthControllerSecurityTest.AdminOnlyTestController.class})
@Import({
    SecurityConfig.class,
    JwtAuthenticationFilter.class,
    JwtService.class,
    GlobalExceptionHandler.class,
    AuthControllerSecurityTest.AdminOnlyTestController.class
})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.jwt.expiration-minutes=60"
})
class AuthControllerSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private AuthService authService;

    @RestController
    static class AdminOnlyTestController {
        @GetMapping("/test/admin-only")
        @PreAuthorize("hasRole('ADMIN')")
        public String adminOnly() {
            return "ok";
        }
    }

    @Test
    void missingTokenReturns401ErrorResponse() throws Exception {
        mockMvc.perform(get("/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.message").value("Authentication required"));
    }

    @Test
    void invalidTokenReturns401ErrorResponse() throws Exception {
        mockMvc.perform(get("/auth/me")
                        .header("Authorization", "Bearer not-a-real-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void validTokenReturns200Profile() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.generateToken(userId, Role.CUSTOMER);
        when(authService.getProfile(any(AuthenticatedUser.class)))
                .thenReturn(new UserResponse(userId, "cust@example.com", "Alice", Role.CUSTOMER));

        mockMvc.perform(get("/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(userId.toString()))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void wrongRoleReturns403ErrorResponse() throws Exception {
        String customerToken = jwtService.generateToken(UUID.randomUUID(), Role.CUSTOMER);

        mockMvc.perform(get("/test/admin-only")
                        .header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.error").value("Forbidden"))
                .andExpect(jsonPath("$.message").value("Access denied"));
    }

    @Test
    void adminRoleAllowedOnAdminEndpoint() throws Exception {
        String adminToken = jwtService.generateToken(UUID.randomUUID(), Role.ADMIN);

        mockMvc.perform(get("/test/admin-only")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
    }

    @Test
    void validationErrorReturns400WithFieldErrors() throws Exception {
        String badBody = """
                {"email": "not-an-email", "password": "short", "name": "", "role": "CUSTOMER"}
                """;

        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors.email").exists())
                .andExpect(jsonPath("$.fieldErrors.password").exists())
                .andExpect(jsonPath("$.fieldErrors.name").exists());
    }

    @Test
    void malformedJsonReturns400ErrorResponse() throws Exception {
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Malformed JSON request body"));
    }

    @Test
    void registerSetsHttpOnlyCookieWithoutTokenInBody() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.generateToken(userId, Role.CUSTOMER);
        UserResponse user = new UserResponse(userId, "alice@example.com", "Alice", Role.CUSTOMER);
        when(authService.register(any(RegisterRequest.class))).thenReturn(new AuthResponse(token, user));

        String body = """
                {"email": "alice@example.com", "password": "strongpassword123", "name": "Alice", "role": "CUSTOMER"}
                """;

        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("access_token=" + token)))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=3600")))
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.id").value(userId.toString()))
                .andExpect(jsonPath("$.email").value("alice@example.com"))
                .andExpect(jsonPath("$.name").value("Alice"))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void loginSetsHttpOnlyCookieWithoutTokenInBody() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.generateToken(userId, Role.CUSTOMER);
        UserResponse user = new UserResponse(userId, "alice@example.com", "Alice", Role.CUSTOMER);
        when(authService.login(any(LoginRequest.class))).thenReturn(new AuthResponse(token, user));

        String body = """
                {"email": "alice@example.com", "password": "strongpassword123"}
                """;

        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("access_token=" + token)))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=3600")))
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.id").value(userId.toString()))
                .andExpect(jsonPath("$.email").value("alice@example.com"))
                .andExpect(jsonPath("$.name").value("Alice"))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void logoutClearsAuthCookieWithoutAuth() throws Exception {
        mockMvc.perform(post("/auth/logout"))
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("access_token=;")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/")));
    }

    @Test
    void validCookieTokenReturns200Profile() throws Exception {
        UUID userId = UUID.randomUUID();
        String token = jwtService.generateToken(userId, Role.CUSTOMER);
        when(authService.getProfile(any(AuthenticatedUser.class)))
                .thenReturn(new UserResponse(userId, "cust@example.com", "Alice", Role.CUSTOMER));

        mockMvc.perform(get("/auth/me")
                        .cookie(new Cookie("access_token", token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(userId.toString()))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
    }

    @Test
    void invalidBearerHeaderDoesNotFallBackToValidCookie() throws Exception {
        UUID userId = UUID.randomUUID();
        String validToken = jwtService.generateToken(userId, Role.CUSTOMER);

        mockMvc.perform(get("/auth/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-real-jwt")
                        .cookie(new Cookie("access_token", validToken)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }
}
