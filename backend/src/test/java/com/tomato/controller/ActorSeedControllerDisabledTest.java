package com.tomato.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ActorSeedController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtService.class, GlobalExceptionHandler.class})
@TestPropertySource(properties = {
    "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
    "app.eval.actors-enabled=false"
})
class ActorSeedControllerDisabledTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void returns404WhenDisabled() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.path").value("/api/eval/actors"));
    }
}
