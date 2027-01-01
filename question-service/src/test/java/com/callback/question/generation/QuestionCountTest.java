package com.callback.question.generation;

import com.callback.question.DTO.GeneratedQuestion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The question maximum is held in code. A fake model calls submitQuestions; no Groq. */
class QuestionCountTest {

    /** Submits the given number of questions, numbered from 1, on every call. */
    private static final class FakeModel implements ChatModel {

        private final int count;
        private int calls;

        private FakeModel(int count) {
            this.count = count;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls++;
            String questions = IntStream.rangeClosed(1, count)
                    .mapToObj(i -> "{\"category\":\"technical\",\"questionText\":\"Q" + i + "\",\"rationale\":\"r\"}")
                    .collect(Collectors.joining(",", "{\"questions\":[", "]}"));
            ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().get(0).call(questions);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
        }

        @Override
        public ChatOptions getDefaultOptions() {
            return ToolCallingChatOptions.builder().build();
        }
    }

    private static QuestionGenerationService service(FakeModel model) {
        return new QuestionGenerationService(ChatClient.builder(model));
    }

    // more than 7, exactly 7, fewer than 7
    @ParameterizedTest
    @CsvSource({"10, 7", "7, 7", "3, 3"})
    void keepsAtMostTheFirstSevenInOrderFromOneCall(int submitted, int kept) {
        FakeModel model = new FakeModel(submitted);

        assertThat(service(model).generate("JD", List.of()).questions())
                .extracting(GeneratedQuestion::questionText)
                .containsExactlyElementsOf(IntStream.rangeClosed(1, kept).mapToObj(i -> "Q" + i).toList());
        assertThat(model.calls).isOne();
    }

    @Test
    void anEmptyBatchIsRetriedAndThenFails() {
        FakeModel model = new FakeModel(0);

        assertThatThrownBy(() -> service(model).generate("JD", List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("Model submitted an empty question batch");
        assertThat(model.calls).isEqualTo(4);
    }
}
