package com.callback.voice.websocket;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The voice_turn line: stage marks in order, the failed stage named, and nothing but ids and numbers. */
class TurnTimerTest {

    private static final UUID QSET = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test
    void aCompletedTurnReportsEveryStageAndTheAudioSent() {
        TurnTimer timer = new TurnTimer(QSET, 3);
        timer.sttDone();
        timer.decisionDone();
        timer.audioSent(40_000);
        timer.audioSent(60_000);
        timer.audioDone();
        timer.saved();

        String line = timer.successLine("advance");

        assertThat(line).startsWith("voice_turn questionSet=" + QSET + " exchange=3 outcome=ok sttMs=")
                .contains("sentences=2 audioBytes=100000")
                .endsWith(" action=advance")
                .doesNotContain("=-1");
    }

    @Test
    void aFailureNamesTheFirstStageThatDidNotFinish() {
        TurnTimer timer = new TurnTimer(QSET, 1);
        assertThat(timer.failedStage()).isEqualTo("stt");

        timer.sttDone();
        assertThat(timer.failedStage()).isEqualTo("decision");
        assertThat(timer.failureLine(new IllegalStateException("Model returned unparseable JSON: secret")))
                .contains("outcome=error", "decisionMs=-1", "failedStage=decision", "error=IllegalStateException")
                .doesNotContain("secret");

        timer.decisionDone();
        assertThat(timer.failedStage()).isEqualTo("tts");
        timer.audioDone();
        assertThat(timer.failedStage()).isEqualTo("save");
    }

    @Test
    void theFirstAudioMarkIsSetOnceAndNotMovedByLaterSentences() throws Exception {
        TurnTimer timer = new TurnTimer(QSET, 1);
        timer.audioSent(1);
        String first = field(timer.successLine("x"), "firstAudioMs");
        Thread.sleep(20);
        timer.audioSent(1);

        assertThat(field(timer.successLine("x"), "firstAudioMs")).isEqualTo(first);
    }

    private static String field(String line, String name) {
        return line.replaceAll(".*\\b" + name + "=(-?\\d+).*", "$1");
    }
}
