package com.callback.voice.websocket;

import com.callback.security.jwt.JwtValidator;
import com.callback.voice.DTO.InterviewQuestionDto;
import com.callback.voice.DTO.QuestionSetDto;
import com.callback.voice.DTO.TurnDecision;
import com.callback.voice.audio.VoiceActivityDetector;
import com.callback.voice.client.PiperClient;
import com.callback.voice.client.QuestionServiceClient;
import com.callback.voice.client.WhisperClient;
import com.callback.voice.session.InterviewSessionRepository;
import com.callback.voice.session.InterviewSessionState;
import com.callback.voice.session.SessionCompletedPublisher;
import com.callback.voice.session.TurnRecord;
import com.callback.voice.tts.TextToSpeechStreamer;
import com.callback.voice.turn.TurnDecisionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The order of frames the interview room sees, through the real handler, utterance buffer, VAD and
 * TTS streamer, with whisper, Groq, Piper, Redis and question-service stubbed. Audio is synthetic
 * PCM: 0.5s of a loud square wave then 1.6s of silence, which completes one utterance.
 */
class VoiceWebSocketHandlerFramesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID QSET = UUID.randomUUID();
    private static final List<InterviewQuestionDto> QUESTIONS = List.of(
            new InterviewQuestionDto("technical", "Q1?", "r1"),
            new InterviewQuestionDto("technical", "Q2?", "r2"));

    private final JwtValidator jwt = mock(JwtValidator.class);
    private final InterviewSessionRepository repository = mock(InterviewSessionRepository.class);
    private final WhisperClient whisper = mock(WhisperClient.class);
    private final TurnDecisionService decisions = mock(TurnDecisionService.class);
    private final PiperClient piper = mock(PiperClient.class);
    private final SessionCompletedPublisher publisher = mock(SessionCompletedPublisher.class);
    private final QuestionServiceClient questions = mock(QuestionServiceClient.class);

    private final java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();

    private VoiceWebSocketHandler handler;

    @BeforeEach
    void setUp() {
        when(jwt.isValid("good")).thenReturn(true);
        when(jwt.extractEmail("good")).thenReturn("cand@example.com");
        when(questions.getQuestionSet(any(), anyString()))
                .thenReturn(Mono.just(new QuestionSetDto(QSET, UUID.randomUUID(), Instant.now(), QUESTIONS)));
        // Lazy like the real Redis save: counts only saves that actually run.
        when(repository.save(any())).thenAnswer(inv -> Mono.fromSupplier(() -> {
            saves.incrementAndGet();
            return inv.<InterviewSessionState>getArgument(0);
        }));
        when(publisher.publishCompleted(any(), any())).thenReturn(Mono.just(UUID.randomUUID()));
        when(piper.synthesize(anyString())).thenAnswer(inv -> Mono.just(("wav:" + inv.getArgument(0)).getBytes()));
        handler = new VoiceWebSocketHandler(jwt, repository, new VoiceActivityDetector(), whisper, decisions,
                new TextToSpeechStreamer(piper), publisher, questions);
    }

    @Test
    void connectSendsSessionThenProgress() {
        startFresh();

        List<Frame> frames = run(List.of());

        assertThat(frames).extracting(Frame::kind).containsExactly("session", "progress");
        assertThat(frames.get(0).json().get("sessionId").asText()).isEqualTo("cand@example.com::" + QSET);
        assertThat(frames.get(1).json().get("questionCount").asInt()).isEqualTo(2);
        assertThat(frames.get(1).json().get("lastReply").isNull()).isTrue();
    }

    @Test
    void aSuccessfulTurnIsThinkingThenTurnThenTheAudioThenListening() {
        startFresh();
        when(whisper.transcribe(any())).thenReturn(Mono.just("Hi, I'm ready."));
        when(decisions.decideNextTurn(anyString(), any()))
                .thenReturn(Mono.just(new TurnDecision("advance", "Welcome. Here is question one?")));

        List<Frame> frames = run(utterance());

        assertThat(frames).extracting(Frame::kind)
                .containsExactly("session", "progress", "thinking", "turn", "audio", "audio", "listening");
        assertThat(saves).hasValue(1);
        JsonNode turn = frames.get(3).json();
        assertThat(turn.get("heard").asText()).isEqualTo("Hi, I'm ready.");
        assertThat(turn.get("reply").asText()).isEqualTo("Welcome. Here is question one?");
        assertThat(turn.get("action").asText()).isEqualTo("advance");
        assertThat(turn.get("exchange").asInt()).isEqualTo(1);
        assertThat(turn.get("questionIndex").asInt()).isZero();
        assertThat(turn.get("questionCount").asInt()).isEqualTo(2);
    }

    @Test
    void aFailedTurnIsThinkingThenErrorWithNoTurnFrame() {
        startFresh();
        when(whisper.transcribe(any())).thenReturn(Mono.just("Hello?"));
        when(decisions.decideNextTurn(anyString(), any())).thenReturn(Mono.error(new IllegalStateException("429")));

        List<Frame> frames = run(utterance());

        assertThat(frames).extracting(Frame::kind).containsExactly("session", "progress", "thinking", "error");
    }

    @Test
    void aTurnWhoseAudioFailsSendsTurnThenErrorAndIsNotCommitted() {
        startFresh();
        when(whisper.transcribe(any())).thenReturn(Mono.just("Hi."));
        when(decisions.decideNextTurn(anyString(), any())).thenReturn(Mono.just(new TurnDecision("advance", "Welcome.")));
        when(piper.synthesize(anyString())).thenReturn(Mono.error(new IllegalStateException("piper down")));

        List<Frame> frames = run(utterance());

        assertThat(frames).extracting(Frame::kind).containsExactly("session", "progress", "thinking", "turn", "error");
        assertThat(saves).hasValue(0);
    }

    @Test
    void anEndingTurnClosesWith1000InsteadOfSendingListening() {
        InterviewSessionState onLast = InterviewSessionState.newSession("cand@example.com::" + QSET, "cand@example.com", QUESTIONS)
                .withTurn(new TurnRecord("Hi.", "advance", "Welcome. Q1?"))
                .withTurn(new TurnRecord("Answer.", "advance", "Q2?"));
        when(repository.loadOrCreate(anyString(), anyString(), any())).thenReturn(Mono.just(onLast));
        when(whisper.transcribe(any())).thenReturn(Mono.just("Final answer."));
        when(decisions.decideNextTurn(anyString(), any())).thenReturn(Mono.just(new TurnDecision("end", "Thanks, that's all.")));

        List<Frame> frames = run(utterance());

        assertThat(frames).extracting(Frame::kind).containsExactly("session", "progress", "thinking", "turn", "audio", "close:1000");
    }

    @Test
    void aResumedConnectReportsWhereTheInterviewStandsAndTheLastReply() {
        InterviewSessionState resumed = InterviewSessionState.newSession("cand@example.com::" + QSET, "cand@example.com", QUESTIONS)
                .withTurn(new TurnRecord("Hi.", "advance", "Welcome. Q1?"))
                .withTurn(new TurnRecord("Vague.", "follow_up", "Could you give an example?"));
        when(repository.loadOrCreate(anyString(), anyString(), any())).thenReturn(Mono.just(resumed));

        JsonNode progress = run(List.of()).get(1).json();

        assertThat(progress.get("exchange").asInt()).isEqualTo(2);
        assertThat(progress.get("questionIndex").asInt()).isZero();
        assertThat(progress.get("followUps").asInt()).isEqualTo(1);
        assertThat(progress.get("lastReply").asText()).isEqualTo("Could you give an example?");
    }

    // --- harness ---

    @Test
    void aTagOnlyOrBlankTranscriptIsIgnoredAndTheRoomGoesBackToListening() {
        startFresh();
        for (String transcript : List.of("", "  \n", "[SOUND]", " [BLANK_AUDIO]\n", "[Music] [NOISE]", "(music)", "(SILENCE)")) {
            when(whisper.transcribe(any())).thenReturn(Mono.just(transcript));

            List<Frame> frames = run(utterance());

            assertThat(frames).as(transcript).extracting(Frame::kind)
                    .containsExactly("session", "progress", "thinking", "listening");
        }
        verifyNoInteractions(decisions);
        assertThat(saves).hasValue(0);
    }

    @Test
    void wordsNextToATagAreStillATurnAndTheTagIsGoneEverywhere() {
        startFresh();
        when(whisper.transcribe(any())).thenReturn(Mono.just(" [BLANK_AUDIO] uh [SOUND] I used\n Kafka (silence) "));
        when(decisions.decideNextTurn(anyString(), any()))
                .thenReturn(Mono.just(new TurnDecision("advance", "Question one?")));

        List<Frame> frames = run(utterance());

        verify(decisions).decideNextTurn(eq("uh I used Kafka"), any());
        assertThat(frames.get(3).json().get("heard").asText()).isEqualTo("uh I used Kafka");
        ArgumentCaptor<InterviewSessionState> saved = ArgumentCaptor.forClass(InterviewSessionState.class);
        verify(repository).save(saved.capture()); // Redis, and what the Kafka event is built from
        assertThat(saved.getValue().history()).extracting(TurnRecord::transcript).containsExactly("uh I used Kafka");
    }

    private void startFresh() {
        when(repository.loadOrCreate(anyString(), anyString(), any())).thenAnswer(inv ->
                Mono.just(InterviewSessionState.newSession(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2))));
    }

    record Frame(String kind, JsonNode json) {}

    /** Runs a connection that sends the given binary chunks, then hangs up; returns what the server sent. */
    private List<Frame> run(List<byte[]> chunks) {
        List<Frame> sent = new CopyOnWriteArrayList<>();
        DataBufferFactory buffers = DefaultDataBufferFactory.sharedInstance;
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getHandshakeInfo()).thenReturn(new HandshakeInfo(
                URI.create("ws://localhost/voice/session?token=good&questionSetId=" + QSET),
                new HttpHeaders(), Mono.empty(), null));
        when(session.getId()).thenReturn("ws-1");
        when(session.bufferFactory()).thenReturn(buffers);
        when(session.textMessage(anyString())).thenAnswer(inv -> new WebSocketMessage(WebSocketMessage.Type.TEXT,
                buffers.wrap(inv.<String>getArgument(0).getBytes(StandardCharsets.UTF_8))));
        when(session.binaryMessage(any())).thenAnswer(inv -> new WebSocketMessage(WebSocketMessage.Type.BINARY,
                inv.<Function<DataBufferFactory, DataBuffer>>getArgument(0).apply(buffers)));
        when(session.send(any())).thenAnswer(inv -> Flux.from(inv.<Publisher<WebSocketMessage>>getArgument(0))
                .doOnNext(m -> sent.add(toFrame(m))).then());
        // Lazy like a real close: recorded when the pipeline reaches it, not when it is assembled.
        when(session.close(any())).thenAnswer(inv -> Mono.fromRunnable(() ->
                sent.add(new Frame("close:" + inv.<CloseStatus>getArgument(0).getCode(), null))));
        List<WebSocketMessage> inbound = new ArrayList<>();
        for (byte[] chunk : chunks) {
            inbound.add(new WebSocketMessage(WebSocketMessage.Type.BINARY, buffers.wrap(chunk)));
        }
        when(session.receive()).thenReturn(Flux.fromIterable(inbound));

        handler.handle(session).block(Duration.ofSeconds(10));
        return sent;
    }

    private static Frame toFrame(WebSocketMessage m) {
        if (m.getType() == WebSocketMessage.Type.BINARY) {
            return new Frame("audio", null);
        }
        try {
            JsonNode json = JSON.readTree(m.getPayloadAsText());
            String type = json.path("type").asText();
            return new Frame(type.equals("state") ? json.get("state").asText() : type, json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 0.5s of speech then 1.6s of silence, in 100ms chunks of 16 kHz 16-bit mono PCM. */
    private static List<byte[]> utterance() {
        List<byte[]> chunks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ByteBuffer loud = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN);
            for (int s = 0; s < 1600; s++) {
                loud.putShort((short) (s % 2 == 0 ? 8000 : -8000));
            }
            chunks.add(loud.array());
        }
        for (int i = 0; i < 16; i++) {
            chunks.add(new byte[3200]);
        }
        return chunks;
    }
}
