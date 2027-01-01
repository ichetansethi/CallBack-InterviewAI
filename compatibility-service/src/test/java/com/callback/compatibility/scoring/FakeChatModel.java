package com.callback.compatibility.scoring;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A stand-in for Groq behind a real ChatClient. A judgment call (no tools) takes the next queued
 * answer, a String or a RuntimeException to throw; the last one repeats. A scoring call runs the
 * submitScores tool. Every call reports 100 input and 20 output tokens.
 */
public class FakeChatModel implements ChatModel {

    final List<Prompt> judgmentPrompts = new ArrayList<>();
    int scoringCalls;
    private final Deque<Object> answers;

    public FakeChatModel(Object... judgmentAnswers) {
        this.answers = new ArrayDeque<>(Arrays.asList(judgmentAnswers));
    }

    public CompatibilityScorer scorer() {
        return new CompatibilityScorer(ChatClient.builder(this).build(), new RateLimitBackoff(0, 0));
    }

    /** One entry of the judgment JSON. */
    public static String entry(int index, boolean supported, String quote, String suggestion) {
        return "{\"requirementIndex\":%d,\"supported\":%s,\"evidenceQuote\":\"%s\",\"suggestion\":\"%s\"}"
                .formatted(index, supported, quote, suggestion);
    }

    public static String judgments(String... entries) {
        return Arrays.stream(entries).collect(Collectors.joining(",", "{\"judgments\":[", "]}"));
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        String text = "done";
        if (prompt.getOptions() instanceof ToolCallingChatOptions options && !options.getToolCallbacks().isEmpty()) {
            scoringCalls++;
            options.getToolCallbacks().get(0).call(
                    "{\"skillsOverlap\":80,\"experienceMatch\":70,\"keywordCoverage\":60,\"semanticSimilarity\":50}");
        } else {
            judgmentPrompts.add(prompt);
            Object answer = answers.size() > 1 ? answers.poll() : answers.peek();
            if (answer instanceof RuntimeException failure) {
                throw failure;
            }
            text = (String) answer;
        }
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
                ChatResponseMetadata.builder().usage(new DefaultUsage(100, 20)).build());
    }

    @Override
    public ChatOptions getDefaultOptions() {
        return ToolCallingChatOptions.builder().build();
    }
}
