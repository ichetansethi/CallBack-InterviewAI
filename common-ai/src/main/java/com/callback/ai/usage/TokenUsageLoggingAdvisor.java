package com.callback.ai.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.core.Ordered;

/**
 * Logs one INFO line per ChatClient call: the feature (call site), model, outcome, tokens and
 * duration, so Groq spend and latency can be traced back to the feature that caused them. Never
 * the prompt or the reply. Callers label the call with
 * {@code .advisors(a -> a.param(TokenUsageLoggingAdvisor.CALL_SITE, "judge-requirement"))};
 * unlabeled calls log as {@value #UNLABELED}.
 *
 * <p>The counts are cumulative across the whole exchange: when the model calls a tool, the
 * OpenAI chat model sends the tool result back in a second request and sums both requests'
 * usage (UsageCalculator), so a tool-calling call's line covers every round trip it made.
 *
 * <p>A call that throws (a 429, a bad key, a timeout) logs {@code outcome=error} with the
 * exception's class name only (its message can carry provider response text) and no token counts:
 * the provider returned no usage. Each retry attempt is its own line.
 */
public class TokenUsageLoggingAdvisor implements CallAdvisor {

    public static final String CALL_SITE = "callback.callSite";
    static final String UNLABELED = "unlabeled";

    private static final Logger log = LoggerFactory.getLogger(TokenUsageLoggingAdvisor.class);

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        long start = System.nanoTime();
        Object callSite = request.context().getOrDefault(CALL_SITE, UNLABELED);
        ChatClientResponse response;
        try {
            response = chain.nextCall(request);
        } catch (RuntimeException e) {
            log.info("llm_usage callSite={} model={} outcome=error error={} durationMs={}",
                    callSite, requestedModel(request), e.getClass().getSimpleName(),
                    (System.nanoTime() - start) / 1_000_000);
            throw e;
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        ChatResponse chatResponse = response.chatResponse();
        ChatResponseMetadata metadata = chatResponse == null ? null : chatResponse.getMetadata();
        Usage usage = metadata == null ? null : metadata.getUsage();
        String model = metadata == null || metadata.getModel() == null || metadata.getModel().isEmpty()
                ? requestedModel(request) : metadata.getModel();

        if (usage == null || usage.getTotalTokens() == null || usage.getTotalTokens() == 0) {
            log.info("llm_usage callSite={} model={} outcome=ok tokens=unavailable durationMs={}",
                    callSite, model, elapsedMs);
        } else {
            log.info("llm_usage callSite={} model={} outcome=ok promptTokens={} completionTokens={} totalTokens={} durationMs={}",
                    callSite, model, usage.getPromptTokens(), usage.getCompletionTokens(),
                    usage.getTotalTokens(), elapsedMs);
        }
        return response;
    }

    private static String requestedModel(ChatClientRequest request) {
        ChatOptions options = request.prompt().getOptions();
        return options == null ? null : options.getModel();
    }

    @Override
    public String getName() {
        return "TokenUsageLoggingAdvisor";
    }

    /** Outermost, so the duration covers every advisor and every tool round trip. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
