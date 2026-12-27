package com.tomato.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.config.SecurityConfig;
import com.tomato.exception.GlobalExceptionHandler;
import com.tomato.security.JwtAuthenticationFilter;
import com.tomato.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = RootController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtService.class, GlobalExceptionHandler.class})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes"
})
class RootControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rootIsPublicAndDescribesDocsAndAuth() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("Tomato Live API"))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.docs").value("/docs"))
                .andExpect(jsonPath("$.openapi").value("/openapi.yaml"))
                .andExpect(jsonPath("$.health").value("/health"))
                .andExpect(jsonPath("$.auth.login").exists())
                .andExpect(jsonPath("$.auth.register").exists())
                .andExpect(jsonPath("$.auth.seedEvalActors").exists());
    }
}
