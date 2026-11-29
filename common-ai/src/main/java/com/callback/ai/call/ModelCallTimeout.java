package com.callback.ai.call;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * A hard wall-clock cap on one ChatClient exchange. Spring AI's internal tool-execution loop has
 * no round cap, and a model can fall into a tool-call repetition loop that never ends (seen with
 * a local 3B model); without a cap one request hangs instead of failing and letting the caller's
 * retry loop take over. The call runs on a daemon thread and is cancelled on timeout.
 */
public final class ModelCallTimeout {

    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "model-call");
        t.setDaemon(true);
        return t;
    });

    private ModelCallTimeout() {
    }

    /**
     * Runs the call and returns its result. A RuntimeException from the call is rethrown as is,
     * so callers can still catch GroqRateLimitException and friends. On timeout it throws
     * IllegalStateException with a TimeoutException cause.
     */
    public static <T> T call(Duration timeout, Supplier<T> modelCall) {
        Future<T> future = EXECUTOR.submit(modelCall::get);
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("Model call exceeded " + timeout.toMillis()
                    + "ms (the caller's time budget, or a runaway tool-call loop)", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Model call failed", cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for model call", e);
        }
    }
}
