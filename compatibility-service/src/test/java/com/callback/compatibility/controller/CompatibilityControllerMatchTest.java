package com.callback.compatibility.controller;

import com.callback.compatibility.model.CompatibilityAnalysis;
import com.callback.compatibility.repository.CompatibilityAnalysisRepository;
import com.callback.compatibility.service.CompatibilityAnalysisService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The JSON of GET /compatibility/{id}. Needs no database: only the repository is mocked. */
class CompatibilityControllerMatchTest {

    private static final String OWNER = "match-owner@example.com";

    private final CompatibilityAnalysisRepository repository = mock(CompatibilityAnalysisRepository.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CompatibilityController(
            new CompatibilityAnalysisService(null, repository, null, "unused"))).build();

    @BeforeEach
    void signIn() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(OWNER, null));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void completedAnalysisHasOverallScoreAndVerdict() throws Exception {
        read(new CompatibilityAnalysis(OWNER, UUID.randomUUID(), UUID.randomUUID(), 80, 85, 70, 75))
                .andExpect(jsonPath("$.overallScore").value(78))
                .andExpect(jsonPath("$.verdict").value("AVERAGE"))
                // the fields that were already there
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.skillsOverlap").value(80))
                .andExpect(jsonPath("$.semanticSimilarity").value(75));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "IN_PROGRESS", "FAILED"})
    void unfinishedAnalysisHasBothFieldsNull(String state) throws Exception {
        CompatibilityAnalysis analysis = CompatibilityAnalysis.pending(OWNER, UUID.randomUUID(), UUID.randomUUID());
        if (state.equals("IN_PROGRESS")) {
            analysis.markInProgress();
        } else if (state.equals("FAILED")) {
            analysis.markFailed("Analysis could not be completed");
        }

        read(analysis)
                .andExpect(jsonPath("$.status").value(state))
                // present in the JSON, with a null value
                .andExpect(jsonPath("$.overallScore").value(nullValue()))
                .andExpect(jsonPath("$.verdict").value(nullValue()));
    }

    private ResultActions read(CompatibilityAnalysis analysis) throws Exception {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.of(analysis));
        return mvc.perform(get("/compatibility/{id}", id)).andExpect(status().isOk());
    }
}
