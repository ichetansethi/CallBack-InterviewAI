package com.callback.voice.websocket;

import com.callback.voice.DTO.InterviewQuestionDto;
import com.callback.voice.DTO.TurnDecision;
import com.callback.voice.session.InterviewSessionState;
import com.callback.voice.session.TurnRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The JSON shape of each text frame the interview room reads. */
class ClientMessagesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<InterviewQuestionDto> QUESTIONS = List.of(
            new InterviewQuestionDto("technical", "Q1?", "r1"),
            new InterviewQuestionDto("technical", "Q2?", "r2"),
            new InterviewQuestionDto("behavioral", "Q3?", "r3"));

    @Test
    void everyFrameHasAType() throws Exception {
        InterviewSessionState fresh = InterviewSessionState.newSession("a@b.c::q", "a@b.c", QUESTIONS);
        for (String frame : List.of(ClientMessages.session("a@b.c::q"), ClientMessages.progress(fresh),
                ClientMessages.thinking(), ClientMessages.listening(), ClientMessages.error(),
                ClientMessages.turn(fresh, "hi", new TurnDecision("advance", "Welcome. Q1?")))) {
            assertThat(JSON.readTree(frame).path("type").asText()).as(frame).isNotEmpty();
        }
    }

    @Test
    void progressOnAFreshSessionIsTheStart() throws Exception {
        JsonNode p = JSON.readTree(ClientMessages.progress(InterviewSessionState.newSession("s", "a@b.c", QUESTIONS)));

        assertThat(p.get("exchange").asInt()).isZero();
        assertThat(p.get("questionIndex").asInt()).isZero();
        assertThat(p.get("questionCount").asInt()).isEqualTo(3);
        assertThat(p.get("followUps").asInt()).isZero();
        assertThat(p.get("lastReply").isNull()).isTrue();
    }

    @Test
    void progressOnAResumedSessionCarriesTheLastReplySoTheRoomCanShowThePendingQuestion() throws Exception {
        InterviewSessionState resumed = InterviewSessionState.newSession("s", "a@b.c", QUESTIONS)
                .withTurn(new TurnRecord("Hi.", "advance", "Welcome! Q1?"))
                .withTurn(new TurnRecord("Answer one.", "advance", "Thanks. Q2?"))
                .withTurn(new TurnRecord("Short answer.", "follow_up", "Could you give an example?"));

        JsonNode p = JSON.readTree(ClientMessages.progress(resumed));

        assertThat(p.get("exchange").asInt()).isEqualTo(3);
        assertThat(p.get("questionIndex").asInt()).isEqualTo(1);
        assertThat(p.get("followUps").asInt()).isEqualTo(1);
        assertThat(p.get("lastReply").asText()).isEqualTo("Could you give an example?");
    }

    @Test
    void aTurnFrameCarriesWhatWasHeardTheReplyAndTheProgressTheTurnMovesTo() throws Exception {
        InterviewSessionState onQ1 = InterviewSessionState.newSession("s", "a@b.c", QUESTIONS)
                .withTurn(new TurnRecord("Hi.", "advance", "Welcome! Q1?"));

        JsonNode t = JSON.readTree(ClientMessages.turn(onQ1, "My answer about \"quotes\"\nand a newline.",
                new TurnDecision("advance", "Thanks. Q2?")));

        assertThat(t.get("type").asText()).isEqualTo("turn");
        assertThat(t.get("exchange").asInt()).isEqualTo(2);
        assertThat(t.get("heard").asText()).isEqualTo("My answer about \"quotes\"\nand a newline.");
        assertThat(t.get("action").asText()).isEqualTo("advance");
        assertThat(t.get("reply").asText()).isEqualTo("Thanks. Q2?");
        assertThat(t.get("questionIndex").asInt()).isEqualTo(1);
        assertThat(t.get("questionCount").asInt()).isEqualTo(3);
        assertThat(t.get("followUps").asInt()).isZero();
    }

    @Test
    void aFollowUpStaysOnTheQuestionAndCountsUp() throws Exception {
        InterviewSessionState onQ1 = InterviewSessionState.newSession("s", "a@b.c", QUESTIONS)
                .withTurn(new TurnRecord("Hi.", "advance", "Welcome! Q1?"));

        JsonNode t = JSON.readTree(ClientMessages.turn(onQ1, "Vague.", new TurnDecision("follow_up", "Which one?")));

        assertThat(t.get("questionIndex").asInt()).isZero();
        assertThat(t.get("followUps").asInt()).isEqualTo(1);
    }

    @Test
    void aSessionWithoutPreparedQuestionsReportsACountOfZero() throws Exception {
        JsonNode p = JSON.readTree(ClientMessages.progress(InterviewSessionState.newSession("s", "a@b.c", List.of())));

        assertThat(p.get("questionCount").asInt()).isZero();
        assertThat(p.get("questionIndex").asInt()).isZero();
    }

    @Test
    void stateAndErrorFramesAreFixed() {
        assertThat(ClientMessages.thinking()).isEqualTo("{\"type\":\"state\",\"state\":\"thinking\"}");
        assertThat(ClientMessages.listening()).isEqualTo("{\"type\":\"state\",\"state\":\"listening\"}");
        assertThat(ClientMessages.error())
                .isEqualTo("{\"type\":\"error\",\"message\":\"Sorry, something went wrong — could you repeat that?\"}");
    }
}
