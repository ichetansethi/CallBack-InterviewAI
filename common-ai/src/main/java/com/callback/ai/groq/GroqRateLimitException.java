package com.callback.ai.groq;

import org.springframework.ai.retry.NonTransientAiException;

import java.time.Duration;

/**
 * An HTTP 429 from the chat model API, carrying the provider's Retry-After hint when it sent one,
 * so a caller's backoff can honor it instead of guessing. Thrown by the handler that
 * GroqErrorHandlingAutoConfiguration installs.
 *
 * <p>It extends NonTransientAiException because that is what Spring AI's default handler throws
 * for a 429, and the message has the same "HTTP 429 - {body}" form. Code that only knows the
 * default (compatibility-service's failure reasons, session-history's listener backoff) sees no
 * difference, and Spring AI's own RetryTemplate still doesn't retry it. A 429 is kept distinct
 * from a malformed tool call, which is a model mistake and is retried by asking again, not by
 * waiting.
 */
public class GroqRateLimitException extends NonTransientAiException {

    private static final Duration[] FALLBACK_DELAYS = {
            Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(8)
    };

    private final Duration retryAfter;

    public GroqRateLimitException(String message, Duration retryAfter) {
        super(message);
        this.retryAfter = retryAfter;
    }

    public GroqRateLimitException(String message, Duration retryAfter, Throwable cause) {
        super(message, cause);
        this.retryAfter = retryAfter;
    }

    /** Null if Groq's response didn't carry a (parseable) Retry-After header. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /**
     * How long to wait before retrying: Groq's own Retry-After when it sent one (it knows its reset
     * window better than a guess), otherwise 2s, 4s, then 8s for every later hit.
     *
     * @param previousHits how many 429s this caller has already waited out for the same request
     */
    public Duration suggestedDelay(int previousHits) {
        return retryAfter != null
                ? retryAfter
                : FALLBACK_DELAYS[Math.min(previousHits, FALLBACK_DELAYS.length - 1)];
    }

    /** The 429 surfaces from inside Spring AI's call, possibly wrapped: looks through the cause chain. */
    public static GroqRateLimitException findIn(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof GroqRateLimitException r) {
                return r;
            }
        }
        return null;
    }
}
