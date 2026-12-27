package com.tomato.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportReply;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/**
 * Answers support questions via Gemini function-calling over {@link OrderFactsService}.
 * Loops up to {@value #MAX_TOOL_ROUNDS} rounds, scopes every tool call to the authorized {@code orderId},
 * and falls back to {@link TemplateSupportAssistant} when the API key is absent, empty, or fails.
 */
@Component
public class GeminiSupportAssistant implements SupportAssistant {

    private static final Logger log = LoggerFactory.getLogger(GeminiSupportAssistant.class);
    private static final int MAX_TOOL_ROUNDS = 4;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String SYSTEM_PROMPT = """
            You are Tomato Live's order support assistant.
            Answer the customer's question concisely using ONLY data returned by the provided tools.
            Always call the relevant tools before answering.
            Never invent, guess, or alter an order status, payment status, rider location, ETA, or delay reason.
            If a tool says no rider is assigned or rider location is unavailable, state that plainly.
            """;

    private final OrderFactsService orderFactsService;
    private final TemplateSupportAssistant fallbackAssistant;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String apiKey;
    private final String model;
    private final long maxTotalDurationMs;

    @Autowired
    public GeminiSupportAssistant(
            OrderFactsService orderFactsService,
            TemplateSupportAssistant fallbackAssistant,
            ObjectMapper objectMapper,
            @Value("${app.support.gemini-api-key:}") String apiKey,
            @Value("${app.support.gemini-model:gemini-3.1-flash-lite}") String model,
            @Value("${app.support.gemini-base-url:https://generativelanguage.googleapis.com}") String baseUrl,
            @Value("${app.support.gemini-timeout-ms:15000}") int timeoutMs) {
        this(
                orderFactsService,
                fallbackAssistant,
                objectMapper,
                buildRestClient(baseUrl, timeoutMs),
                apiKey,
                model,
                Math.max(timeoutMs, 500));
    }

    GeminiSupportAssistant(
            OrderFactsService orderFactsService,
            TemplateSupportAssistant fallbackAssistant,
            ObjectMapper objectMapper,
            RestClient restClient,
            String apiKey,
            String model) {
        this(orderFactsService, fallbackAssistant, objectMapper, restClient, apiKey, model, 15_000L);
    }

    GeminiSupportAssistant(
            OrderFactsService orderFactsService,
            TemplateSupportAssistant fallbackAssistant,
            ObjectMapper objectMapper,
            RestClient restClient,
            String apiKey,
            String model,
            long maxTotalDurationMs) {
        this.orderFactsService = orderFactsService;
        this.fallbackAssistant = fallbackAssistant;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.model = model != null && !model.isBlank() ? model.trim() : "gemini-3.1-flash-lite";
        this.maxTotalDurationMs = maxTotalDurationMs;
    }

    @Override
    public SupportReply answer(UUID orderId, String question, SupportFactsBundle facts) {
        if (!StringUtils.hasText(apiKey)) {
            return fallbackAssistant.answer(orderId, question, facts);
        }

        try {
            String geminiText = callGeminiWithTools(orderId, question);
            if (!StringUtils.hasText(geminiText)) {
                log.warn("Gemini returned an empty answer for order {}; using fallback", orderId);
                return fallbackAssistant.answer(orderId, question, facts);
            }
            return new SupportReply(geminiText.trim(), "gemini");
        } catch (Exception ex) {
            log.warn("Gemini support call failed for order {}: {}; using fallback", orderId, ex.getMessage());
            return fallbackAssistant.answer(orderId, question, facts);
        }
    }

    private String callGeminiWithTools(UUID orderId, String question) throws Exception {
        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", "Order ID: " + orderId + "\nQuestion: " + question))));

        List<Map<String, Object>> tools = buildToolDeclarations();
        long deadlineNanos = System.nanoTime() + Duration.ofMillis(maxTotalDurationMs).toNanos();

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            if (round > 0 && System.nanoTime() >= deadlineNanos) {
                throw new IllegalStateException("Exceeded total Gemini support timeout budget");
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", SYSTEM_PROMPT))));
            body.put("contents", contents);
            body.put("tools", tools);
            if (round == 0) {
                body.put("toolConfig", Map.of(
                        "functionCallingConfig", Map.of("mode", "ANY")));
            }

            String rawResponse = restClient.post()
                    .uri("/v1beta/models/{model}:generateContent", model)
                    .header("x-goog-api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);

            if (!StringUtils.hasText(rawResponse)) {
                throw new IllegalStateException("Empty response from Gemini");
            }
            JsonNode response = objectMapper.readTree(rawResponse);

            JsonNode contentNode = response.path("candidates").path(0).path("content");
            JsonNode partsNode = contentNode.path("parts");
            if (!partsNode.isArray() || partsNode.isEmpty()) {
                throw new IllegalStateException("Gemini response had no content parts");
            }

            List<Map<String, Object>> functionResponseParts = new ArrayList<>();
            StringBuilder textBuilder = new StringBuilder();

            for (JsonNode part : partsNode) {
                if (part.hasNonNull("functionCall")) {
                    String toolName = part.path("functionCall").path("name").asText("");
                    // Always scope tool calls to the already-authorized orderId.
                    Map<String, Object> toolResult = executeTool(toolName, orderId);
                    functionResponseParts.add(Map.of(
                            "functionResponse", Map.of(
                                    "name", toolName,
                                    "response", toolResult)));
                } else if (part.hasNonNull("text")) {
                    if (!textBuilder.isEmpty()) {
                        textBuilder.append(' ');
                    }
                    textBuilder.append(part.path("text").asText());
                }
            }

            if (functionResponseParts.isEmpty()) {
                return textBuilder.toString();
            }

            contents.add(objectMapper.convertValue(contentNode, MAP_TYPE));
            contents.add(Map.of(
                    "role", "user",
                    "parts", functionResponseParts));
        }

        throw new IllegalStateException("Exceeded maximum Gemini tool-calling rounds");
    }

    private Map<String, Object> executeTool(String toolName, UUID orderId) {
        Object result = switch (toolName) {
            case "getOrderStatus" -> orderFactsService.getOrderStatus(orderId);
            case "getDeliveryEtaAndLocation" -> orderFactsService.getDeliveryEtaAndLocation(orderId);
            case "classifyDelayReason" -> orderFactsService.classifyDelayReason(orderId);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
        return objectMapper.convertValue(result, MAP_TYPE);
    }

    private static List<Map<String, Object>> buildToolDeclarations() {
        Map<String, Object> noParams = Map.of("type", "OBJECT", "properties", Map.of());
        return List.of(Map.of(
                "functionDeclarations", List.of(
                        Map.of(
                                "name", "getOrderStatus",
                                "description", "Fetch the current order status, payment status, restaurant, timestamps, and rider assignment flag.",
                                "parameters", noParams),
                        Map.of(
                                "name", "getDeliveryEtaAndLocation",
                                "description", "Fetch the assigned rider's live location, online status, remaining distance, and ETA.",
                                "parameters", noParams),
                        Map.of(
                                "name", "classifyDelayReason",
                                "description", "Run deterministic delay-reason classification rules for the order.",
                                "parameters", noParams))));
    }

    private static RestClient buildRestClient(String baseUrl, int timeoutMs) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        Duration timeout = Duration.ofMillis(Math.max(timeoutMs, 500));
        requestFactory.setConnectTimeout(timeout);
        requestFactory.setReadTimeout(timeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }
}
