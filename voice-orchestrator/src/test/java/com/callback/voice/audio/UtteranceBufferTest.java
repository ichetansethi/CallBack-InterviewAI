package com.callback.voice.audio;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.assertj.core.api.Assertions.assertThat;

class UtteranceBufferTest {

    private final UtteranceBuffer buffer = new UtteranceBuffer(new VoiceActivityDetector());

    @Test
    void doesNotFlagEndOfUtteranceWhileOnlySilenceHasArrived() {
        for (int i = 0; i < 50; i++) {
            assertThat(buffer.append(silentChunk(20))).isFalse();
        }
    }

    @Test
    void flagsEndOfUtteranceAfterSpeechFollowedByEnoughTrailingSilence() {
        // 400ms of speech (>= MIN_SPEECH_MS_BEFORE_FLUSH), then silence until it crosses SILENCE_HOLD_MS.
        boolean endOfUtterance = false;
        for (int i = 0; i < 20; i++) { // 20 * 20ms = 400ms speech
            endOfUtterance = buffer.append(loudChunk(20));
        }
        assertThat(endOfUtterance).isFalse();

        for (int i = 0; i < 85 && !endOfUtterance; i++) { // up to 1700ms silence (SILENCE_HOLD_MS = 1500)
            endOfUtterance = buffer.append(silentChunk(20));
        }

        assertThat(endOfUtterance).isTrue();
    }

    @Test
    void doesNotFlagEndOfUtteranceOnAMidThoughtPauseUnderTheHoldThreshold() {
        // Regression test for a live-tested bug: a candidate pausing ~1.2s mid-sentence to think
        // was previously flushed as end-of-utterance (SILENCE_HOLD_MS was 700ms). A pause under
        // the current 1500ms threshold must not flush, so speech resuming after it is still part
        // of the same utterance.
        boolean endOfUtterance = false;
        for (int i = 0; i < 20; i++) { // 400ms speech
            endOfUtterance = buffer.append(loudChunk(20));
        }
        for (int i = 0; i < 60; i++) { // 1200ms thinking pause — under SILENCE_HOLD_MS
            endOfUtterance = buffer.append(silentChunk(20));
        }
        assertThat(endOfUtterance).isFalse();

        endOfUtterance = buffer.append(loudChunk(20)); // candidate resumes speaking
        assertThat(endOfUtterance).isFalse();
    }

    @Test
    void flushAsWavProducesAValidHeaderAndResetsState() {
        buffer.append(loudChunk(20));
        byte[] wav = buffer.flushAsWav();

        assertThat(new String(wav, 0, 4)).isEqualTo("RIFF");
        assertThat(new String(wav, 8, 4)).isEqualTo("WAVE");
        assertThat(wav.length).isGreaterThan(44);

        // A fresh append right after flush must not immediately re-trigger end-of-utterance.
        assertThat(buffer.append(silentChunk(20))).isFalse();
    }

    @Test
    void keepsOnlyHalfASecondOfTheSilenceBeforeSpeech() {
        for (int i = 0; i < 600; i++) { // a minute of waiting
            buffer.append(silentChunk(100));
        }
        buffer.append(loudChunk(400));

        assertThat(buffer.flushAsWav()).hasSize(44 + bytesFor(500 + 400));
    }

    @Test
    void aBlipTooShortToBeSpeechDoesNotMakeThePauseAccumulate() {
        buffer.append(loudChunk(100));
        for (int i = 0; i < 600; i++) {
            assertThat(buffer.append(silentChunk(100))).isFalse();
        }
        buffer.append(loudChunk(400));

        assertThat(buffer.flushAsWav()).hasSize(44 + bytesFor(500 + 400));
    }

    @Test
    void speechAndThePausesInsideItAreKeptWhole() {
        buffer.append(loudChunk(400));
        buffer.append(silentChunk(1200));
        buffer.append(loudChunk(200));

        assertThat(buffer.flushAsWav()).hasSize(44 + bytesFor(1800));
    }

    private static int bytesFor(int durationMs) {
        return samplesFor(durationMs) * 2;
    }

    private static ByteBuffer silentChunk(int durationMs) {
        return pcm16(new short[samplesFor(durationMs)]);
    }

    private static ByteBuffer loudChunk(int durationMs) {
        short[] samples = new short[samplesFor(durationMs)];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (short) (i % 2 == 0 ? 10_000 : -10_000);
        }
        return pcm16(samples);
    }

    private static int samplesFor(int durationMs) {
        return 16_000 * durationMs / 1000;
    }

    private static ByteBuffer pcm16(short[] samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }
        buf.flip();
        return buf;
    }

}
