package com.tomato.service;

import com.tomato.dto.SupportFactsBundle;
import com.tomato.dto.SupportReply;
import java.util.UUID;

public interface SupportAssistant {

    SupportReply answer(UUID orderId, String question, SupportFactsBundle facts);
}
