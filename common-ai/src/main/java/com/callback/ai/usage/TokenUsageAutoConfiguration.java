package com.callback.ai.usage;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientCustomizer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/**
 * Adds {@link TokenUsageLoggingAdvisor} to every ChatClient.Builder that Spring AI's
 * ChatClientAutoConfiguration hands out, so services get usage logging by depending on
 * common-ai, with no changes to how they build their ChatClient.
 */
@AutoConfiguration
@ConditionalOnClass(ChatClient.class)
public class TokenUsageAutoConfiguration {

    @Bean
    public ChatClientCustomizer tokenUsageLoggingCustomizer() {
        return builder -> builder.defaultAdvisors(new TokenUsageLoggingAdvisor());
    }
}
