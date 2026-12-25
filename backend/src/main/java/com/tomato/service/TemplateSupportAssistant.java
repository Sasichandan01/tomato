package com.tomato.service;

import com.tomato.dto.SupportDelayClassification;
import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportOrderFacts;
import com.tomato.dto.SupportReply;
import com.tomato.dto.SupportTrackingFacts;
import com.tomato.entity.OrderStatus;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Deterministic fallback assistant that formats answers strictly from {@link SupportFactsBundle}
 * when Gemini is unconfigured, unreachable, or returns an empty response.
 */
@Component
public class TemplateSupportAssistant {

    public SupportReply answer(UUID orderId, String question, SupportFactsBundle facts) {
        SupportOrderFacts order = facts.order();
        SupportTrackingFacts tracking = facts.tracking();
        SupportDelayClassification delay = facts.delay();

        StringBuilder reply = new StringBuilder();
        reply.append("Order ").append(orderId)
                .append(" from ").append(order.restaurantName())
                .append(" is currently ").append(order.status())
                .append(" (payment: ").append(order.paymentStatus()).append("). ");

        if (order.status() == OrderStatus.DELIVERED || order.status() == OrderStatus.CANCELLED) {
            reply.append(delay.summary());
            return new SupportReply(reply.toString(), "fallback");
        }

        if (tracking.riderAssigned()) {
            if (Boolean.TRUE.equals(tracking.riderOnline()) && tracking.riderLat() != null && tracking.riderLng() != null) {
                reply.append("Your rider is online at (")
                        .append(String.format("%.4f, %.4f", tracking.riderLat(), tracking.riderLng()))
                        .append("). ");
            } else {
                reply.append("A rider is assigned, but we do not have a recent online location ping. ");
            }
        } else {
            reply.append("No rider has been assigned yet. ");
        }

        reply.append("Estimated arrival is about ")
                .append(tracking.etaMinutes())
                .append(" minute(s) (")
                .append(tracking.distanceKm())
                .append(" km remaining). ");

        reply.append("Delay check (").append(delay.reason()).append("): ")
                .append(delay.summary());

        return new SupportReply(reply.toString(), "fallback");
    }
}
