package com.callback.voice.websocket;

import java.util.UUID;

/**
 * Stage timings for one spoken turn, measured from the moment the utterance is flushed (the end of
 * the 1.5s silence hold), logged as one {@code voice_turn} line so reply latency can be split into
 * its stages. Each mark is cumulative milliseconds since the flush; a stage that never finished is
 * -1, and on failure the first unfinished stage is named.
 *
 * <p>Ids and numbers only, never transcript or reply text, and never the session id (it contains
 * the candidate's email): a turn is identified by question set and exchange number.
 */
final class TurnTimer {

    private final long startNanos = System.nanoTime();
    private final UUID questionSetId;
    private final int exchange;

    private volatile long sttMs = -1;
    private volatile long decisionMs = -1;
    private volatile long firstAudioMs = -1;
    private volatile long audioDoneMs = -1;
    private volatile long savedMs = -1;
    private volatile int sentences;
    private volatile long audioBytes;

    TurnTimer(UUID questionSetId, int exchange) {
        this.questionSetId = questionSetId;
        this.exchange = exchange;
    }

    void sttDone() { sttMs = elapsedMs(); }
    void decisionDone() { decisionMs = elapsedMs(); }
    void audioDone() { audioDoneMs = elapsedMs(); }
    void saved() { savedMs = elapsedMs(); }

    void audioSent(int bytes) {
        if (firstAudioMs < 0) {
            firstAudioMs = elapsedMs();
        }
        sentences++;
        audioBytes += bytes;
    }

    String successLine(String action) {
        return line("ok") + " action=" + action;
    }

    String noSpeechLine() {
        return line("no_speech");
    }

    String failureLine(Throwable error) {
        return line("error") + " failedStage=" + failedStage() + " error=" + error.getClass().getSimpleName();
    }

    String failedStage() {
        if (sttMs < 0) return "stt";
        if (decisionMs < 0) return "decision";
        if (audioDoneMs < 0) return "tts";
        if (savedMs < 0) return "save";
        return "close";
    }

    private String line(String outcome) {
        return "voice_turn questionSet=" + questionSetId + " exchange=" + exchange + " outcome=" + outcome
                + " sttMs=" + sttMs + " decisionMs=" + decisionMs + " firstAudioMs=" + firstAudioMs
                + " audioDoneMs=" + audioDoneMs + " savedMs=" + savedMs + " totalMs=" + elapsedMs()
                + " sentences=" + sentences + " audioBytes=" + audioBytes;
    }

    private long elapsedMs() {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
