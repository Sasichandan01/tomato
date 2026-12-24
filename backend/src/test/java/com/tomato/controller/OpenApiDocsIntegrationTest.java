package com.tomato.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "app.dispatch.enabled=false",
            "app.eval.actors-enabled=true",
            "app.jwt.secret=this-is-a-test-secret-key-at-least-32-bytes",
            "app.payment.webhook-secret=test-webhook-secret"
        })
@Testcontainers(disabledWithoutDocker = true)
class OpenApiDocsIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void docsUiLoadsWithoutJwt() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).containsIgnoringCase("swagger");
    }

    @Test
    void apiDocsIncludesRequiredRoutesAndBearerSecurityScheme() throws Exception {
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v3/api-docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);

        JsonNode root = objectMapper.readTree(response.body());
        assertThat(root.path("info").path("title").asText()).isEqualTo("Tomato Live API");
        assertThat(root.path("components").path("securitySchemes").has("bearerAuth")).isTrue();

        JsonNode paths = root.path("paths");
        assertThat(paths.has("/health")).isTrue();
        assertThat(paths.has("/api/orders")).isTrue();
        assertThat(paths.has("/api/orders/{id}")).isTrue();
        assertThat(paths.has("/api/orders/{id}/status")).isTrue();
        assertThat(paths.has("/api/orders/{id}/track")).isTrue();
        assertThat(paths.has("/api/riders/{id}/location")).isTrue();
        assertThat(paths.has("/api/riders/{id}/offers")).isTrue();
        assertThat(paths.has("/api/riders/{id}/offers/{offerId}/accept")).isTrue();
        assertThat(paths.has("/api/payments/webhook")).isTrue();
        assertThat(paths.has("/api/support/ask")).isTrue();
        assertThat(paths.has("/api/eval/actors")).isTrue();
    }
}
