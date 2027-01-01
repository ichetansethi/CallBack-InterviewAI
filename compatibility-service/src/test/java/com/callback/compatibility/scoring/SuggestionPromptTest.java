package com.callback.compatibility.scoring;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.support.ToolCallbacks;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** What the judge is told about suggestions, in the system prompt and the tool's schema. */
class SuggestionPromptTest {

    @Test
    void theJudgeIsToldNotToInventExperience() {
        ChatClient chatClient = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        // The mock never calls the tool, so scoring fails; only the prompt matters here.
        catchThrowable(() -> new CompatibilityScorer(chatClient, new RateLimitBackoff(0, 0))
                .score("JD", List.of(new RequirementEvidence("Kafka", List.of()))));

        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        verify(chatClient.prompt(), atLeastOnce()).system(system.capture());
        assertThat(system.getValue().replaceAll("\\s+", " "))
                .contains("only reframe or emphasise experience that the evidence actually shows")
                .contains("Not shown in your resume")
                .contains("Never write a sample resume bullet")
                .contains("Never state a number of years");
        assertThat(ToolCallbacks.from(new JudgmentRecorder())[0].getToolDefinition().inputSchema())
                .contains("No sample bullets, no years");
    }
}
