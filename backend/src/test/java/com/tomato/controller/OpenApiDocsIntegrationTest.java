package com.tomato.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.yaml.snakeyaml.Yaml;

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
    void docsUiLoadsWithoutJwtAndPointsToStaticOpenApiYaml() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        HttpResponse<String> docsResponse = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/docs"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(docsResponse.statusCode()).isEqualTo(200);
        assertThat(docsResponse.body()).containsIgnoringCase("swagger");

        HttpResponse<String> configResponse = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v3/api-docs/swagger-config"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(configResponse.statusCode()).isEqualTo(200);
        JsonNode config = objectMapper.readTree(configResponse.body());
        assertThat(config.path("url").asText()).isEqualTo("/openapi.yaml");
    }

    @Test
    @SuppressWarnings("unchecked")
    void openApiYamlIsValidUnauthenticatedUnthrottledAndComplete() throws Exception {
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/openapi.yaml"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-RateLimit-Bucket")).isEmpty();

        Map<String, Object> root = new Yaml().load(response.body());
        assertThat(root.get("openapi")).isEqualTo("3.0.3");

        Map<String, Object> info = (Map<String, Object>) root.get("info");
        assertThat(info.get("title")).isEqualTo("Tomato Live API");

        Map<String, Object> components = (Map<String, Object>) root.get("components");
        Map<String, Object> securitySchemes = (Map<String, Object>) components.get("securitySchemes");
        assertThat(securitySchemes).containsKeys("bearerAuth", "cookieAuth");

        Map<String, Object> paths = (Map<String, Object>) root.get("paths");
        assertThat(paths).containsKeys(
                "/health",
                "/auth/register",
                "/auth/login",
                "/auth/logout",
                "/auth/me",
                "/api/eval/actors",
                "/api/orders",
                "/api/orders/{id}",
                "/api/orders/{id}/status",
                "/api/orders/{id}/track",
                "/api/payments/webhook",
                "/api/riders/{id}/location",
                "/api/riders/{id}/offers",
                "/api/riders/{id}/offers/{offerId}/accept",
                "/api/dispatch/surge",
                "/api/support/ask");
        assertThat(paths).hasSize(16);

        assertResponseCodes(paths, "/health", "get", "200", "405", "503");
        assertResponseCodes(paths, "/auth/register", "post", "201", "400", "403", "409", "429");
        assertResponseCodes(paths, "/api/orders", "post", "200", "201", "400", "401", "403", "404", "422", "429");
        assertResponseCodes(paths, "/api/orders/{id}/status", "post", "200", "400", "401", "403", "404", "409", "429");
        assertResponseCodes(paths, "/api/payments/webhook", "post", "200", "400", "401", "404", "409");
        assertResponseCodes(paths, "/api/riders/{id}/offers/{offerId}/accept", "post", "200", "401", "403", "404", "409");

        Map<String, Object> trackGet = getOperation(paths, "/api/orders/{id}/track", "get");
        Map<String, Object> track200 = (Map<String, Object>) ((Map<String, Object>) trackGet.get("responses")).get("200");
        Map<String, Object> trackContent = (Map<String, Object>) track200.get("content");
        assertThat(trackContent).containsKey("text/event-stream");

        List<String> refs = new ArrayList<>();
        collectRefs(root, refs);
        assertThat(refs).isNotEmpty();
        for (String ref : refs) {
            assertThat(ref).startsWith("#/components/");
            String[] parts = ref.substring(2).split("/");
            Object current = root;
            for (String part : parts) {
                assertThat(current).isInstanceOf(Map.class);
                Map<String, Object> map = (Map<String, Object>) current;
                assertThat(map).as("Resolving $ref %s (segment '%s')", ref, part).containsKey(part);
                current = map.get(part);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getOperation(Map<String, Object> paths, String path, String method) {
        Map<String, Object> pathItem = (Map<String, Object>) paths.get(path);
        return (Map<String, Object>) pathItem.get(method);
    }

    @SuppressWarnings("unchecked")
    private void assertResponseCodes(Map<String, Object> paths, String path, String method, String... expectedCodes) {
        Map<String, Object> operation = getOperation(paths, path, method);
        Map<String, Object> responses = (Map<String, Object>) operation.get("responses");
        assertThat(responses).as("Responses for %s %s", method.toUpperCase(), path).containsKeys(expectedCodes);
    }

    @SuppressWarnings("unchecked")
    private void collectRefs(Object node, List<String> refs) {
        if (node instanceof Map<?, ?> map) {
            Object ref = map.get("$ref");
            if (ref instanceof String refStr) {
                refs.add(refStr);
            }
            for (Object value : map.values()) {
                collectRefs(value, refs);
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                collectRefs(item, refs);
            }
        }
    }
}
