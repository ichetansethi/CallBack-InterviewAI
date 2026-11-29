package com.callback.ai.usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientCustomizer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class TokenUsageLoggingAdvisorTest {

    /** A ChatModel that answers "ok" with fixed usage and model name. */
    private static ChatModel stubModel(DefaultUsage usage) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().model("test-model");
                if (usage != null) {
                    metadata.usage(usage);
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))), metadata.build());
            }
        };
    }

    @Test
    void logsTokenCountsAndCallSite(CapturedOutput output) {
        ChatClient client = ChatClient.builder(stubModel(new DefaultUsage(120, 30)))
                .defaultAdvisors(new TokenUsageLoggingAdvisor())
                .build();

        String content = client.prompt()
                .user("hi")
                .advisors(a -> a.param(TokenUsageLoggingAdvisor.CALL_SITE, "judge-requirement"))
                .call()
                .content();

        assertThat(content).isEqualTo("ok");
        assertThat(output).contains("llm_usage callSite=judge-requirement model=test-model outcome=ok "
                + "promptTokens=120 completionTokens=30 totalTokens=150 durationMs=");
    }

    @Test
    void unlabeledCallAndMissingUsageStillLog(CapturedOutput output) {
        ChatClient client = ChatClient.builder(stubModel(null))
                .defaultAdvisors(new TokenUsageLoggingAdvisor())
                .build();

        client.prompt().user("hi").call().content();

        assertThat(output).contains("llm_usage callSite=unlabeled model=test-model outcome=ok tokens=unavailable");
    }

    @Test
    void aFailedCallLogsOutcomeErrorWithTheExceptionClassButNotItsMessageOrThePrompt(CapturedOutput output) {
        ChatModel failing = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new IllegalStateException("HTTP 401 - Invalid API Key");
            }
        };
        ChatClient client = ChatClient.builder(failing).defaultAdvisors(new TokenUsageLoggingAdvisor()).build();

        assertThatThrownBy(() -> client.prompt()
                .user("secret candidate answer")
                .advisors(a -> a.param(TokenUsageLoggingAdvisor.CALL_SITE, "turn-decision"))
                .call()
                .content())
                .isInstanceOf(IllegalStateException.class);

        assertThat(output).contains("llm_usage callSite=turn-decision model=")
                .contains("outcome=error error=IllegalStateException durationMs=")
                .doesNotContain("Invalid API Key")
                .doesNotContain("secret candidate answer");
    }

    @Test
    void theLineNeverContainsThePromptOrTheReply(CapturedOutput output) {
        ChatClient client = ChatClient.builder(stubModel(new DefaultUsage(1, 1)))
                .defaultAdvisors(new TokenUsageLoggingAdvisor()).build();

        client.prompt().system("system secret").user("user secret").call().content();

        assertThat(output).contains("llm_usage").doesNotContain("system secret").doesNotContain("user secret")
                .doesNotContain("content=ok");
    }

    @Test
    void autoConfigurationRegistersCustomizerThatAddsTheAdvisor(CapturedOutput output) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TokenUsageAutoConfiguration.class))
                .run(context -> {
                    ChatClientCustomizer customizer = context.getBean(ChatClientCustomizer.class);
                    ChatClient.Builder builder = ChatClient.builder(stubModel(new DefaultUsage(5, 2)));
                    customizer.customize(builder);

                    builder.build().prompt().user("hi").call().content();

                    assertThat(output).contains("promptTokens=5 completionTokens=2 totalTokens=7");
                });
    }
}
