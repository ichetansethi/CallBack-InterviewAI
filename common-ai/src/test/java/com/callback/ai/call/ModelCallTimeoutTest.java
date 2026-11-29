package com.callback.ai.call;

import com.callback.ai.groq.GroqRateLimitException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelCallTimeoutTest {

    @Test
    void returnsTheCallsResult() {
        assertThat(ModelCallTimeout.call(Duration.ofSeconds(1), () -> "ok")).isEqualTo("ok");
    }

    @Test
    void aCallThatOutrunsTheTimeoutFailsWithATimeoutCause() {
        assertThatThrownBy(() -> ModelCallTimeout.call(Duration.ofMillis(100), () -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "late";
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeded 100ms")
                .hasCauseInstanceOf(TimeoutException.class);
    }

    @Test
    void aRuntimeExceptionFromTheCallIsRethrownUnwrapped() {
        GroqRateLimitException rateLimit = new GroqRateLimitException("HTTP 429", null);

        assertThatThrownBy(() -> ModelCallTimeout.call(Duration.ofSeconds(1), () -> {
            throw rateLimit;
        })).isSameAs(rateLimit);
    }
}
