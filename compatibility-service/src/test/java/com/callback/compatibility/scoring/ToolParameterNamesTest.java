package com.callback.compatibility.scoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Guards the parent pom's maven-compiler-plugin {@code <parameters>true</parameters>}: without it
 * the bytecode loses parameter names and Spring AI sends these tools' parameters to the model as
 * arg0/arg1, which breaks the tool calls without failing any build or unit test. Reads the schema
 * Spring AI builds from the recorder class itself, so it needs no model and no Spring context.
 */
class ToolParameterNamesTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void scoreOnlyRecorderKeepsItsParameterNames() throws Exception {
        assertThat(parameterNames(new ScoreOnlyRecorder()))
                .containsExactlyInAnyOrder("skillsOverlap", "experienceMatch", "keywordCoverage", "semanticSimilarity");
    }

    @Test
    void judgmentRecorderKeepsItsParameterNames() throws Exception {
        assertThat(parameterNames(new JudgmentRecorder()))
                .containsExactlyInAnyOrder("supported", "suggestionIfNotSupported");
    }

    private static List<String> parameterNames(Object recorder) throws Exception {
        ToolCallback[] callbacks = ToolCallbacks.from(recorder);
        assertThat(callbacks).hasSize(1);
        JsonNode schema = JSON.readTree(callbacks[0].getToolDefinition().inputSchema());
        List<String> names = new ArrayList<>();
        schema.path("properties").fieldNames().forEachRemaining(names::add);
        return names;
    }
}
