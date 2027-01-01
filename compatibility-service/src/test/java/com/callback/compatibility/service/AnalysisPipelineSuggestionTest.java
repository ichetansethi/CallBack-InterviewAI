package com.callback.compatibility.service;

import com.callback.compatibility.rag.RagRetrievalService;
import com.callback.compatibility.scoring.FakeChatModel;
import com.callback.compatibility.scoring.RequirementExtractor;
import com.callback.compatibility.scoring.TweakSuggestion;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.callback.compatibility.scoring.FakeChatModel.entry;
import static com.callback.compatibility.scoring.FakeChatModel.judgments;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The honest-suggestion check still runs on what the batched judgment returns. */
class AnalysisPipelineSuggestionTest {

    @Test
    void anInventedClaimFromTheBatchedCallIsReplaced() {
        RequirementExtractor extractor = mock(RequirementExtractor.class);
        when(extractor.extract(eq("JD"), any())).thenReturn(List.of("Redis"));
        FakeChatModel model = new FakeChatModel(judgments(entry(1, false, "", "Used Redis to cache reads.")));
        AnalysisPipeline pipeline = new AnalysisPipeline(mock(RagRetrievalService.class), extractor, model.scorer());

        assertThat(pipeline.run("JD", "Java developer", UUID.randomUUID()).suggestions()).containsExactly(
                new TweakSuggestion("Redis",
                        "Not shown in your resume: Redis. Add it only if it is true, or build that experience first."));
    }
}
