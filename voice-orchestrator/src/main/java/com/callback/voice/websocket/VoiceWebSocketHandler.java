package com.callback.voice.websocket;

import com.callback.security.jwt.JwtValidator;
import com.callback.voice.DTO.TurnDecision;
import com.callback.voice.audio.UtteranceBuffer;
import com.callback.voice.audio.VoiceActivityDetector;
import com.callback.voice.client.QuestionServiceClient;
import com.callback.voice.client.QuestionSetNotFoundException;
import com.callback.voice.client.WhisperClient;
import com.callback.voice.session.InterviewSessionRepository;
import com.callback.voice.session.InterviewSessionState;
import com.callback.voice.session.SessionCompletedPublisher;
import com.callback.voice.session.TurnRecord;
import com.callback.voice.tts.TextToSpeechStreamer;
import com.callback.voice.turn.TurnDecisionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

@Component
public class VoiceWebSocketHandler implements WebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(VoiceWebSocketHandler.class);

    /** Whisper marks non-speech sound as a tag, e.g. [BLANK_AUDIO] or (music). */
    private static final Pattern NON_SPEECH_TAG = Pattern.compile("\\[[^\\[\\]]*]|\\([^()]*\\)");

    private final JwtValidator jwtValidator;
    private final InterviewSessionRepository sessionRepository;
    private final VoiceActivityDetector voiceActivityDetector;
    private final WhisperClient whisperClient;
    private final TurnDecisionService turnDecisionService;
    private final TextToSpeechStreamer textToSpeechStreamer;
    private final SessionCompletedPublisher sessionCompletedPublisher;
    private final QuestionServiceClient questionServiceClient;

    public VoiceWebSocketHandler(JwtValidator jwtValidator,
                                 InterviewSessionRepository sessionRepository,
                                 VoiceActivityDetector voiceActivityDetector,
                                 WhisperClient whisperClient,
                                 TurnDecisionService turnDecisionService,
                                 TextToSpeechStreamer textToSpeechStreamer,
                                 SessionCompletedPublisher sessionCompletedPublisher, QuestionServiceClient questionServiceClient) {
        this.jwtValidator = jwtValidator;
        this.sessionRepository = sessionRepository;
        this.voiceActivityDetector = voiceActivityDetector;
        this.whisperClient = whisperClient;
        this.turnDecisionService = turnDecisionService;
        this.textToSpeechStreamer = textToSpeechStreamer;
        this.sessionCompletedPublisher = sessionCompletedPublisher;
        this.questionServiceClient = questionServiceClient;
    }

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        String token = extractQueryParam(session, "token");
        if (token == null || !jwtValidator.isValid(token)) {
            return session.close(CloseStatus.POLICY_VIOLATION.withReason("invalid token"));
        }

        String questionSetIdRaw = extractQueryParam(session, "questionSetId");
        if (questionSetIdRaw == null) {
            return session.close(CloseStatus.POLICY_VIOLATION.withReason("questionSetId required"));
        }
        UUID questionSetId;
        try {
            questionSetId = UUID.fromString(questionSetIdRaw);
        } catch (IllegalArgumentException e) {
            return session.close(CloseStatus.POLICY_VIOLATION.withReason("questionSetId must be a UUID"));
        }

        String ownerEmail = jwtValidator.extractEmail(token);
        // The resumable identity of an interview is (who + which question set), not a client-chosen
        // id: reconnecting with the same token and questionSetId always lands on the same Redis
        // session, so there's no separate sessionId for the client to track or pass back. Because
        // this key embeds ownerEmail, a different user can never collide with someone else's
        // session even if they guess a questionSetId — they'd just get their own (and
        // question-service's own ownership check below would reject them, since only the real
        // owner's token can ever successfully fetch that question set to populate a session).
        String sessionId = ownerEmail + "::" + questionSetId;
        String bearerToken = "Bearer " + token;

        return questionServiceClient.getQuestionSet(questionSetId, bearerToken)
                .flatMap(qs -> sessionRepository.loadOrCreate(sessionId, ownerEmail, qs.questions())
                        .flatMap(state -> state.hasEnded()
                                ? finishPendingHandOff(state, questionSetId)
                                        .then(sessionRepository.loadOrCreate(sessionId, ownerEmail, qs.questions()))
                                : Mono.just(state)))
                .flatMap(state -> runInterview(session, state, questionSetId))
                .onErrorResume(QuestionSetNotFoundException.class, e ->
                        session.close(CloseStatus.POLICY_VIOLATION.withReason("question set not found or not owned")))
                .onErrorResume(e -> {
                    log.error("Failed to initialize session for question set {}: {}", questionSetId, e.toString());
                    return session.close(CloseStatus.SERVER_ERROR);
                });
    }

    /**
     * The interview in Redis already ended, but its hand-off didn't finish (publish failed, the
     * Redis delete failed, or the service died in between). Never resume it: re-publish under the
     * history id it already has (a no-op downstream if the first send did land), clear it, and
     * let the caller start a fresh interview. If this publish fails too, the connection closes
     * with the session still in Redis for the next attempt.
     */
    private Mono<Void> finishPendingHandOff(InterviewSessionState ended, UUID questionSetId) {
        log.info("Session {} reconnected after its interview ended; finishing hand-off (history id {})",
                ended.sessionId(), ended.completedSessionId());
        return sessionCompletedPublisher.publishCompleted(ended, questionSetId).then();
    }

    private Mono<Void> runInterview(WebSocketSession session, InterviewSessionState state, UUID questionSetId) {
        AtomicReference<InterviewSessionState> stateRef = new AtomicReference<>(state);
        UtteranceBuffer utteranceBuffer = new UtteranceBuffer(voiceActivityDetector);

        return sendText(session, ClientMessages.session(state.sessionId()))
                .then(sendText(session, ClientMessages.progress(state)))
                .then(session.receive()
                        .concatMap(message -> handleIncomingAudioChunk(session, message, stateRef, utteranceBuffer, questionSetId))
                        .then())
                // Fires on normal completion, error, or cancellation alike. Only an "end" decision
                // hands the session to session-history-service (see closeIfInterviewEnded); any other
                // disconnect leaves it resumable in Redis until the TTL.
                .doFinally(signalType -> log.info("Connection ended ({}) for session {} after {} turn(s)",
                        signalType, stateRef.get().sessionId(), stateRef.get().turnCount()));
    }

    /** Deferred, so the frame is built when it is sent, in pipeline order. */
    private Mono<Void> sendText(WebSocketSession session, String json) {
        return session.send(Mono.fromSupplier(() -> session.textMessage(json)));
    }

    private String extractQueryParam(WebSocketSession session, String name) {
        return UriComponentsBuilder.fromUri(session.getHandshakeInfo().getUri())
                .build()
                .getQueryParams()
                .getFirst(name);
    }

    private Mono<Void> handleIncomingAudioChunk(WebSocketSession session, WebSocketMessage message,
                                                 AtomicReference<InterviewSessionState> stateRef,
                                                 UtteranceBuffer utteranceBuffer, UUID questionSetId) {
        if (message.getType() != WebSocketMessage.Type.BINARY) {
            // Only binary frames carry audio; anything else (e.g. a future text control message) is ignored for now.
            return Mono.empty();
        }

        boolean endOfUtterance = utteranceBuffer.append(message.getPayload().asByteBuffer());
        if (!endOfUtterance) {
            return Mono.empty();
        }

        byte[] utteranceWav = utteranceBuffer.flushAsWav();
        TurnTimer timer = new TurnTimer(questionSetId, stateRef.get().turnCount() + 1);
        return sendText(session, ClientMessages.thinking())
                .then(whisperClient.transcribe(utteranceWav))
                .doOnNext(transcript -> timer.sttDone())
                .flatMap(transcript -> isNoSpeech(transcript)
                        ? ignoreNoSpeech(session, timer)
                        : processTurn(session, transcript, stateRef, questionSetId, timer))
                // One failed utterance (Whisper/Groq/Piper down, a bad transcription) shouldn't
                // tear down the whole interview connection — log it, tell the candidate, and wait
                // for the next one. Turn state was never committed for this attempt (see
                // processTurn), so the candidate's next utterance is answering the same question.
                .onErrorResume(e -> {
                    log.info(timer.failureLine(e));
                    log.error("Turn processing failed on session {}: {}", stateRef.get().sessionId(), e.toString());
                    return sendFallbackMessage(session)
                            .onErrorResume(sendFailure -> {
                                log.error("Failed to deliver fallback message on session {}: {}",
                                        stateRef.get().sessionId(), sendFailure.toString());
                                return Mono.empty();
                            });
                });
    }

    /** Blank, or nothing but tags. Words next to a tag still count as speech. */
    private static boolean isNoSpeech(String transcript) {
        return NON_SPEECH_TAG.matcher(transcript).replaceAll("").isBlank();
    }

    /** No turn: no model call, nothing saved. "listening" undoes the "thinking" already sent. */
    private Mono<Void> ignoreNoSpeech(WebSocketSession session, TurnTimer timer) {
        log.info(timer.noSpeechLine());
        return sendText(session, ClientMessages.listening());
    }

    private Mono<Void> sendFallbackMessage(WebSocketSession session) {
        return sendText(session, ClientMessages.error());
    }

    private Mono<Void> processTurn(WebSocketSession session, String transcript,
                                   AtomicReference<InterviewSessionState> stateRef, UUID questionSetId,
                                   TurnTimer timer) {
        InterviewSessionState current = stateRef.get();

        // Commit only after the response has actually been synthesized and sent — not before
        // attempting delivery. That way a failure partway through (e.g. Piper is down) leaves the
        // session at its prior turn instead of silently advancing past a question the candidate
        // never heard. This doesn't guarantee the candidate actually heard it (no client-side ack
        // — that's real added complexity: ack timeouts, lost-ack vs. lost-message, retry policy —
        // deliberately not built here), only that the bytes were handed to the WebSocket
        // successfully.
        return turnDecisionService.decideNextTurn(transcript, current)
                .doOnNext(decision -> timer.decisionDone())
                .flatMap(decision -> sendText(session, ClientMessages.turn(current, transcript, decision))
                        .then(textToSpeechStreamer.speak(session, decision.responseText(), timer::audioSent))
                        .doOnSuccess(v -> timer.audioDone())
                        .then(saveTurn(current, transcript, decision, stateRef))
                        .doOnSuccess(v -> {
                            timer.saved();
                            log.info(timer.successLine(decision.action()));
                        })
                        // An ending turn closes the socket instead: the close (1000) is its end marker.
                        .then("end".equalsIgnoreCase(decision.action())
                                ? closeIfInterviewEnded(session, decision, stateRef, questionSetId)
                                : sendText(session, ClientMessages.listening())))
                .then();
    }

    private Mono<InterviewSessionState> saveTurn(InterviewSessionState current, String transcript,
                                                  TurnDecision decision, AtomicReference<InterviewSessionState> stateRef) {
        InterviewSessionState updated = current.withTurn(new TurnRecord(transcript, decision.action(), decision.responseText()));
        return sessionRepository.save(updated).doOnNext(stateRef::set);
    }

    // The model closes out the interview itself via the "end" action (see TurnDecisionService).
    // Closing here — after its closing remark has already been spoken and the turn saved — is what
    // makes the session reach a clean end state instead of the connection just sitting open
    // indefinitely once the interview is logically over. It's also the one point where the
    // interview is known to be complete, so it's where the transcript is handed off.
    private Mono<Void> closeIfInterviewEnded(WebSocketSession session, TurnDecision decision,
                                             AtomicReference<InterviewSessionState> stateRef, UUID questionSetId) {
        if (!"end".equalsIgnoreCase(decision.action())) {
            return Mono.empty();
        }
        // Deferred: this Mono is assembled before saveTurn runs, and must read stateRef only after
        // it has been updated with the final (closing) turn.
        return Mono.defer(() -> {
                    InterviewSessionState finished = stateRef.get();
                    log.info("Interview ended by model decision on session {}; publishing and closing connection.",
                            finished.sessionId());
                    return sessionCompletedPublisher.publishCompleted(finished, questionSetId)
                            .then()
                            // A failed hand-off must not keep the candidate's connection open: the
                            // transcript stays in Redis (see SessionCompletedPublisher) and is logged here.
                            .onErrorResume(e -> {
                                log.error("Failed to publish session-completed for session {}; transcript left in Redis: {}",
                                        finished.sessionId(), e.toString());
                                return Mono.empty();
                            });
                })
                .then(session.close(CloseStatus.NORMAL));
    }

}
