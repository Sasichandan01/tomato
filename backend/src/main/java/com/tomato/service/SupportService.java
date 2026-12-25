package com.tomato.service;

import com.tomato.dto.SupportAskResponse;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportReply;
import com.tomato.security.AuthenticatedUser;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Authorizes order ownership before loading facts or calling the assistant,
 * ensuring non-owners cannot leak order state or consume LLM quota.
 */
@Service
public class SupportService {

    private final OrderFactsService orderFactsService;
    private final SupportAssistant supportAssistant;

    public SupportService(OrderFactsService orderFactsService, SupportAssistant supportAssistant) {
        this.orderFactsService = orderFactsService;
        this.supportAssistant = supportAssistant;
    }

    public SupportAskResponse ask(UUID orderId, String question, AuthenticatedUser actor) {
        orderFactsService.authorizeAccess(orderId, actor);
        SupportFactsBundle facts = orderFactsService.getFactsBundle(orderId);
        SupportReply reply = supportAssistant.answer(orderId, question, facts);

        return new SupportAskResponse(
                orderId,
                reply.answer(),
                facts.order().status(),
                facts.delay().reason(),
                facts.delay().summary(),
                facts.tracking().etaMinutes(),
                reply.source(),
                facts);
    }
}
