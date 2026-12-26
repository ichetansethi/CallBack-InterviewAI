package com.callback.session.listener;

import org.junit.jupiter.api.Tag;
import com.callback.session.DTO.SessionCompletedEvent;
import com.callback.session.DTO.TranscriptTurnDto;
import com.callback.session.model.FeedbackSummary;
import com.callback.session.repository.FeedbackSummaryRepository;
import com.callback.session.repository.InterviewSessionRepository;
import com.callback.session.repository.TranscriptTurnRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * One session-completed event must cost exactly one feedback generation. Live runs on 2026-11-29
 * showed two generate-feedback calls per scripted interview: the first save failed with HHH000437
 * and Kafka redelivered. The cause was the test script, not this service: it deleted the session
 * rows while feedback was still being generated (the last test here reproduces that), so the save
 * pointed at a deleted session. Real and full-size events store everything with one model call.
 *
 * <p>The listener is called directly, as the Kafka container would, against real Postgres; the
 * chat model is a stub that counts calls. Kafka points at a dead port with topic auto-creation off,
 * so nothing here touches a broker.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.kafka.bootstrap-servers=localhost:1",
        "spring.kafka.admin.auto-create=false",
})
@Tag("integration")
class SessionCompletedSingleFeedbackTest {

    private static final int QUESTIONS = 7;

    /** Feedback for every question, as a real 7-question interview gets. */
    private static final String FEEDBACK_JSON = """
            {"overallSummary":"Clear, concrete answers.","clarityScore":8,"structureScore":7,"technicalDepthScore":8,
             "perQuestion":[%s]}""".formatted(java.util.stream.IntStream.range(0, QUESTIONS)
            .mapToObj(i -> "{\"questionText\":\"Question %d?\",\"feedbackText\":\"Feedback %d.\"}".formatted(i, i))
            .collect(java.util.stream.Collectors.joining(",")));

    @MockitoBean
    private ChatModel chatModel;

    @Autowired
    private SessionCompletedListener listener;

    @Autowired
    private InterviewSessionRepository sessionRepository;

    @Autowired
    private TranscriptTurnRepository turnRepository;

    @Autowired
    private FeedbackSummaryRepository feedbackRepository;

    @Autowired
    private TransactionTemplate tx;

    private final UUID sessionId = UUID.randomUUID();

    @BeforeEach
    void stubModel() {
        when(chatModel.call(any(Prompt.class)))
                .thenAnswer(inv -> new ChatResponse(List.of(new Generation(new AssistantMessage(FEEDBACK_JSON)))));
    }

    @AfterEach
    void cleanUp() {
        feedbackRepository.findBySessionId(sessionId).ifPresent(feedbackRepository::delete);
        turnRepository.deleteAll(turnRepository.findBySessionIdOrderByTurnIndexAsc(sessionId));
        sessionRepository.deleteById(sessionId);
    }

    @Test
    void theFirstDeliveryStoresTheSessionTranscriptAndFeedbackWithOneModelCall() {
        listener.handle(event());

        verify(chatModel, times(1)).call(any(Prompt.class));
        assertThat(sessionRepository.findById(sessionId)).isPresent();
        assertThat(turnRepository.findBySessionIdOrderByTurnIndexAsc(sessionId)).hasSize(2 * QUESTIONS);
        tx.executeWithoutResult(status -> {
            FeedbackSummary summary = feedbackRepository.findBySessionId(sessionId).orElseThrow();
            assertThat(summary.getClarityScore()).isEqualTo(8);
            assertThat(summary.getPerQuestion()).hasSize(QUESTIONS);
        });
    }

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void theRealStrongRunEventStoresFeedbackOnFirstDelivery() throws Exception {
        SessionCompletedEvent recorded;
        try (var in = new org.springframework.core.io.ClassPathResource("fixtures/session-completed-strong.json").getInputStream()) {
            recorded = json.readValue(in, SessionCompletedEvent.class);
        }
        SessionCompletedEvent event = new SessionCompletedEvent(sessionId, recorded.ownerEmail(), recorded.questionSetId(),
                recorded.transcript(), recorded.startedAt(), recorded.endedAt());

        listener.handle(event);

        verify(chatModel, times(1)).call(any(Prompt.class));
        assertThat(feedbackRepository.findBySessionId(sessionId)).isPresent();
    }

    @Test
    void aRedeliveryAfterSuccessCallsTheModelNoMoreTimes() {
        listener.handle(event());
        listener.handle(event());

        verify(chatModel, times(1)).call(any(Prompt.class));
        assertThat(turnRepository.findBySessionIdOrderByTurnIndexAsc(sessionId)).hasSize(2 * QUESTIONS);
    }

    @Test
    void deletingTheSessionWhileFeedbackIsBeingGeneratedFailsTheSaveAndARedeliveryRecreatesIt() {
        // What voice_interview_run.py's cleanup used to do: delete the rows mid-generation.
        when(chatModel.call(any(Prompt.class))).thenAnswer(inv -> {
            turnRepository.deleteAll(turnRepository.findBySessionIdOrderByTurnIndexAsc(sessionId));
            sessionRepository.deleteById(sessionId);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(FEEDBACK_JSON))));
        });

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> listener.handle(event()))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(feedbackRepository.findBySessionId(sessionId)).isEmpty();

        when(chatModel.call(any(Prompt.class)))
                .thenAnswer(inv -> new ChatResponse(List.of(new Generation(new AssistantMessage(FEEDBACK_JSON)))));
        listener.handle(event());

        verify(chatModel, times(2)).call(any(Prompt.class));
        assertThat(sessionRepository.findById(sessionId)).isPresent();
        assertThat(feedbackRepository.findBySessionId(sessionId)).isPresent();
    }

    private SessionCompletedEvent event() {
        return new SessionCompletedEvent(sessionId, "single-fb-" + sessionId + "@example.com", UUID.randomUUID(),
                java.util.stream.IntStream.range(0, QUESTIONS).boxed().flatMap(i -> java.util.stream.Stream.of(
                        new TranscriptTurnDto("COACH", "Question " + i + "?", "JD item " + i, 2 * i),
                        new TranscriptTurnDto("CANDIDATE", "A concrete answer to question " + i + ".", null, 2 * i + 1))).toList(),
                Instant.parse("2026-11-29T15:00:00Z"), Instant.parse("2026-11-29T15:10:00Z"));
    }
}
