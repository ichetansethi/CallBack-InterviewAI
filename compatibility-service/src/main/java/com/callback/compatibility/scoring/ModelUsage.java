package com.callback.compatibility.scoring;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.core.Ordered;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts one analysis's model calls and tokens. One instance per analysis, added to each of its
 * ChatClient calls. A failed attempt is a call with no tokens. A tool call is one call here but two
 * requests to the provider, with the tokens of both (see TokenUsageLoggingAdvisor).
 */
public class ModelUsage implements CallAdvisor {

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong tokens = new AtomicLong();

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        calls.incrementAndGet();
        ChatClientResponse response = chain.nextCall(request);
        ChatResponse chat = response.chatResponse();
        if (chat != null && chat.getMetadata().getUsage() != null
                && chat.getMetadata().getUsage().getTotalTokens() != null) {
            tokens.addAndGet(chat.getMetadata().getUsage().getTotalTokens());
        }
        return response;
    }

    public int calls() {
        return calls.get();
    }

    public long totalTokens() {
        return tokens.get();
    }

    @Override
    public String getName() {
        return "ModelUsage";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }
}
