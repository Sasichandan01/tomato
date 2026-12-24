package com.tomato.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tomato.dto.SupportAskResponse;
import com.tomato.dto.SupportDelayClassification;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportOrderFacts;
import com.tomato.dto.SupportTrackingFacts;
import com.tomato.entity.DelayReason;
import com.tomato.entity.OrderStatus;
import com.tomato.entity.PaymentStatus;
import com.tomato.entity.Role;
import com.tomato.security.AuthenticatedUser;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class SupportServiceTest {

    private OrderFactsService orderFactsService;
    private TemplateSupportAssistant fallbackAssistant;
    private ObjectMapper objectMapper;
    private UUID orderId;
    private UUID customerId;
    private SupportFactsBundle sampleFacts;

    @BeforeEach
    void setUp() {
        orderFactsService = mock(OrderFactsService.class);
        fallbackAssistant = new TemplateSupportAssistant();
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        orderId = UUID.randomUUID();
        customerId = UUID.randomUUID();

        SupportOrderFacts orderFacts = new SupportOrderFacts(
                orderId,
                OrderStatus.READY,
                PaymentStatus.PAID,
                UUID.randomUUID(),
                "Spice Garden",
                false,
                Instant.parse("2026-12-24T11:45:00Z"),
                Instant.parse("2026-12-24T11:46:00Z"),
                Instant.parse("2026-12-24T11:55:00Z"),
                null,
                null,
                null,
                false,
                2);
        SupportTrackingFacts trackingFacts = new SupportTrackingFacts(
                false, null, null, null, null, 2.5, 360, 6.0);
        SupportDelayClassification delay = new SupportDelayClassification(
                DelayReason.OFFER_TIMED_OUT,
                "2 rider offer(s) timed out while assigning this order. Dispatch is retrying nearby riders.");
        sampleFacts = new SupportFactsBundle(orderFacts, trackingFacts, delay);

        when(orderFactsService.getFactsBundle(orderId)).thenReturn(sampleFacts);
        when(orderFactsService.getOrderStatus(orderId)).thenReturn(orderFacts);
        when(orderFactsService.getDeliveryEtaAndLocation(orderId)).thenReturn(trackingFacts);
        when(orderFactsService.classifyDelayReason(orderId)).thenReturn(delay);
    }

    @Test
    void fallsBackToTemplateWhenGeminiApiKeyIsMissing() {
        RestClient restClient = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com").build();
        GeminiSupportAssistant assistant = new GeminiSupportAssistant(
                orderFactsService, fallbackAssistant, objectMapper, restClient, "", "gemini-3.1-flash-lite");
        SupportService supportService = new SupportService(orderFactsService, assistant);

        SupportAskResponse response = supportService.ask(
                orderId, "Why is my order late?", new AuthenticatedUser(customerId, Role.CUSTOMER));

        verify(orderFactsService).authorizeAccess(orderId, new AuthenticatedUser(customerId, Role.CUSTOMER));
        assertThat(response.source()).isEqualTo("fallback");
        assertThat(response.status()).isEqualTo(OrderStatus.READY);
        assertThat(response.delayReason()).isEqualTo(DelayReason.OFFER_TIMED_OUT);
        assertThat(response.etaMinutes()).isEqualTo(6.0);
        assertThat(response.answer()).contains("READY").contains("OFFER_TIMED_OUT").contains("Spice Garden");
    }

    @Test
    void executesGeminiToolCallsAndReturnsGroundedAnswer() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withSuccess("""
                        {
                          "candidates": [{
                            "content": {
                              "role": "model",
                              "parts": [
                                {"functionCall": {"name": "getOrderStatus", "args": {}}},
                                {"functionCall": {"name": "classifyDelayReason", "args": {}}}
                              ]
                            }
                          }]
                        }
                        """, MediaType.APPLICATION_JSON));

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-api-key"))
                .andRespond(withSuccess("""
                        {
                          "candidates": [{
                            "content": {
                              "role": "model",
                              "parts": [
                                {"text": "Your order is READY at Spice Garden. Delay reason: OFFER_TIMED_OUT."}
                              ]
                            }
                          }]
                        }
                        """, MediaType.APPLICATION_JSON));

        GeminiSupportAssistant assistant = new GeminiSupportAssistant(
                orderFactsService, fallbackAssistant, objectMapper, builder.build(), "test-api-key", "gemini-3.1-flash-lite");
        SupportService supportService = new SupportService(orderFactsService, assistant);

        SupportAskResponse response = supportService.ask(
                orderId, "Why is my order late?", new AuthenticatedUser(customerId, Role.CUSTOMER));

        server.verify();
        verify(orderFactsService).getOrderStatus(orderId);
        verify(orderFactsService).classifyDelayReason(orderId);
        assertThat(response.source()).isEqualTo("gemini");
        assertThat(response.answer()).isEqualTo("Your order is READY at Spice Garden. Delay reason: OFFER_TIMED_OUT.");
        assertThat(response.delayReason()).isEqualTo(DelayReason.OFFER_TIMED_OUT);
        assertThat(response.facts()).isEqualTo(sampleFacts);
    }

    @Test
    void fallsBackToTemplateWhenGeminiReturnsError() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://generativelanguage.googleapis.com");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite:generateContent"))
                .andRespond(withServerError());

        GeminiSupportAssistant assistant = new GeminiSupportAssistant(
                orderFactsService, fallbackAssistant, objectMapper, builder.build(), "test-api-key", "gemini-3.1-flash-lite");
        SupportService supportService = new SupportService(orderFactsService, assistant);

        SupportAskResponse response = supportService.ask(
                orderId, "Where is my order?", new AuthenticatedUser(customerId, Role.CUSTOMER));

        server.verify();
        assertThat(response.source()).isEqualTo("fallback");
        assertThat(response.delayReason()).isEqualTo(DelayReason.OFFER_TIMED_OUT);
        assertThat(response.answer()).contains("Spice Garden");
    }
}
