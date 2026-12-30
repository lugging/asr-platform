package com.example.asr.application.context;

import com.example.asr.core.exception.RecognitionTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Carries request-scoped trace metadata, deadline and native cancellation hooks without
 * leaking ONNX Runtime types outside infrastructure adapters.
 */
public final class RecognitionContext {

    public interface CancellationHandle extends AutoCloseable {
        @Override
        void close();
    }

    private final String requestId;
    private final long createdAtNanos;
    private final long deadlineNanos;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<Runnable> cancelCallbacks = new CopyOnWriteArrayList<>();

    public RecognitionContext(String requestId, Duration timeout) {
        this(
                (requestId == null || requestId.isBlank())
                        ? "asr-" + UUID.randomUUID().toString().substring(0, 8)
                        : requestId,
                System.nanoTime(),
                System.nanoTime() + Objects.requireNonNull(timeout, "timeout must not be null").toNanos());
    }

    public RecognitionContext(String requestId, long createdAtNanos, long deadlineNanos) {
        this.requestId = Objects.requireNonNull(requestId, "requestId must not be null");
        this.createdAtNanos = createdAtNanos;
        this.deadlineNanos = deadlineNanos;
    }

    public String requestId() {
        return requestId;
    }

    public long createdAtNanos() {
        return createdAtNanos;
    }

    public long deadlineNanos() {
        return deadlineNanos;
    }

    public long remainingNanos() {
        return deadlineNanos - System.nanoTime();
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public boolean isExpired() {
        return remainingNanos() <= 0L;
    }

    public void checkDeadline() {
        if (cancelled.get()) {
            throw new RecognitionTimeoutException("Recognition request was cancelled or timed out: " + requestId);
        }
        if (isExpired()) {
            cancel();
            throw new RecognitionTimeoutException("Recognition request exceeded deadline: " + requestId);
        }
    }

    public void cancel() {
        if (cancelled.compareAndSet(false, true)) {
            for (Runnable callback : cancelCallbacks) {
                try {
                    callback.run();
                } catch (RuntimeException ignored) {
                    // Best-effort cancellation hook; worker cleanup still runs in finally.
                }
            }
        }
    }

    public CancellationHandle onCancel(Runnable callback) {
        Objects.requireNonNull(callback, "callback must not be null");
        cancelCallbacks.add(callback);
        if (cancelled.get()) {
            try {
                callback.run();
            } catch (RuntimeException ignored) {
                // Best-effort immediate invocation if already cancelled.
            }
        }
        return () -> cancelCallbacks.remove(callback);
    }
}
