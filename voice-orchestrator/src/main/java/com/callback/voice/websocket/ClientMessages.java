package com.callback.voice.websocket;

import com.callback.voice.DTO.TurnDecision;
import com.callback.voice.session.InterviewSessionState;
import com.callback.voice.session.TurnRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The text frames sent to the client alongside the binary reply audio, so the interview room can
 * show captions, progress and a "thinking" state. Every frame has a {@code type}:
 *
 * <ul>
 *   <li>{@code session}: once, on connect: {@code sessionId}.</li>
 *   <li>{@code progress}: right after {@code session}, on every connect including a resume: where the
 *       interview stands, plus the last interviewer reply so a resumed room can show the pending
 *       question.</li>
 *   <li>{@code state}: {@code thinking} as soon as an utterance is complete (the reply is ~4-6s
 *       away); {@code listening} once a reply has been fully sent and the turn saved, which also marks
 *       the end of the reply audio. It also follows {@code thinking} on its own when the utterance
 *       held no speech.</li>
 *   <li>{@code turn}: after the decision, before the reply audio: what was heard, the reply text and
 *       the progress the turn moves to. It is not committed until {@code state: listening} follows;
 *       if an {@code error} frame comes instead, the turn was discarded and progress is unchanged.</li>
 *   <li>{@code error}: the turn failed; the candidate should repeat their answer.</li>
 * </ul>
 *
 * <p>{@code questionIndex} is 0-based; {@code questionCount} is 0 for a session with no prepared
 * questions. {@code exchange} counts committed exchanges (in {@code turn}, the one this turn would make).
 */
final class ClientMessages {

    static final String ERROR_MESSAGE = "Sorry, something went wrong — could you repeat that?";

    private static final ObjectMapper JSON = new ObjectMapper();

    private ClientMessages() {
    }

    static String session(String sessionId) {
        return write(map("type", "session", "sessionId", sessionId));
    }

    static String progress(InterviewSessionState state) {
        Map<String, Object> m = progressFields("progress", state);
        m.put("lastReply", state.history() == null || state.history().isEmpty()
                ? null : state.history().getLast().responseText());
        return write(m);
    }

    static String thinking() {
        return write(map("type", "state", "state", "thinking"));
    }

    static String listening() {
        return write(map("type", "state", "state", "listening"));
    }

    /** {@code before} is the committed state; the progress fields are what the turn moves it to. */
    static String turn(InterviewSessionState before, String heard, TurnDecision decision) {
        InterviewSessionState after = before.withTurn(new TurnRecord(heard, decision.action(), decision.responseText()));
        Map<String, Object> m = progressFields("turn", after);
        m.put("heard", heard);
        m.put("action", decision.action());
        m.put("reply", decision.responseText());
        return write(m);
    }

    static String error() {
        return write(map("type", "error", "message", ERROR_MESSAGE));
    }

    private static Map<String, Object> progressFields(String type, InterviewSessionState state) {
        int count = state.questions() == null ? 0 : state.questions().size();
        Map<String, Object> m = map("type", type, "exchange", state.turnCount());
        m.put("questionIndex", count == 0 ? 0 : state.currentQuestionIndex());
        m.put("questionCount", count);
        m.put("followUps", state.followUpCountForCurrentQuestion());
        return m;
    }

    private static Map<String, Object> map(String k1, Object v1, String k2, Object v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }

    private static String write(Map<String, Object> message) {
        try {
            return JSON.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
