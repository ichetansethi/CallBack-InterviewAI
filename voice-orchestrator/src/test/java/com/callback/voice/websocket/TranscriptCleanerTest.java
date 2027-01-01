package com.callback.voice.websocket;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TranscriptCleanerTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[BLANK_AUDIO] I used Kafka            | I used Kafka",
            "I used [MUSIC] Kafka (silence)        | I used Kafka",
            "(upbeat music) Yes. [ Silence ]       | Yes.",
            "Kafka[BLANK_AUDIO]                    | Kafka",
            "lookup is O(n), or arr[i], step (1).  | lookup is O(n), or arr[i], step (1).",
    })
    void removesTagsAndKeepsSpeech(String transcript, String expected) {
        assertThat(TranscriptCleaner.clean(transcript)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  \n ", "[SOUND]", "(music) [NOISE].", " (SILENCE)\n"})
    void leavesNothingWhenThereWasNoSpeech(String transcript) {
        assertThat(TranscriptCleaner.clean(transcript)).isEmpty();
    }
}
