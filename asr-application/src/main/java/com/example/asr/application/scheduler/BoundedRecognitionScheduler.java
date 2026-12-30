package com.example.asr.application.scheduler;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.application.metrics.AsrMetricsRecorder;
import com.example.asr.core.exception.RecognitionTimeoutException;
import com.example.asr.core.exception.ServiceBusyException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Bounded recognition task scheduler.
 * Key invariant: HTTP timeout completes the caller's future and triggers cooperative native
 * termination via RecognitionContext#cancel(), while the worker thread retains its execution
 * slot until the native call actually exits and resources are closed.
 */
public final class BoundedRecognitionScheduler implements RecognitionScheduler, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BoundedRecognitionScheduler.class);

    private final ThreadPoolExecutor workerPool;
    private final ScheduledExecutorService watchdog;
    private final Duration queueTimeout;
    private final AsrMetricsRecorder metrics;
    private final AtomicBoolean accepting = new AtomicBoolean(true);

    public BoundedRecognitionScheduler(
            int workers,
            int queueCapacity,
            Duration queueTimeout,
            AsrMetricsRecorder metrics) {
        if (workers <= 0) {
            throw new IllegalArgumentException("workers must be >= 1");
        }
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be >= 1");
        }
        this.queueTimeout = Objects.requireNonNull(queueTimeout, "queueTimeout must not be null");
        this.metrics = metrics == null ? AsrMetricsRecorder.noop() : metrics;

        AtomicInteger threadIdx = new AtomicInteger(1);
        ThreadFactory workerFactory = runnable -> {
            Thread t = new Thread(runnable, "asr-worker-" + threadIdx.getAndIncrement());
            t.setDaemon(false);
            return t;
        };

        this.workerPool = new ThreadPoolExecutor(
                workers,
                workers,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                workerFactory,
                new ThreadPoolExecutor.AbortPolicy());

        this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "asr-timeout-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public <T> CompletionStage<T> submit(RecognitionContext context, RecognitionTask<T> task) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(task, "task must not be null");

        if (!accepting.get()) {
            metrics.recordRejected();
            return CompletableFuture.failedFuture(
                    new ServiceBusyException("ASR instance is draining and not accepting new tasks"));
        }

        long remainingNanos = context.remainingNanos();
        if (remainingNanos <= 0L) {
            metrics.recordTimeout("entry");
            return CompletableFuture.failedFuture(
                    new RecognitionTimeoutException("Request already exceeded deadline before scheduling"));
        }

        CompletableFuture<T> resultFuture = new CompletableFuture<>();
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        long enqueuedAtNanos = System.nanoTime();
        AtomicBoolean started = new AtomicBoolean(false);

        Runnable work = () -> {
            if (!started.compareAndSet(false, true)) {
                return;
            }
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            if (callerMdc != null) {
                MDC.setContextMap(callerMdc);
            } else {
                MDC.clear();
            }
            MDC.put("requestId", context.requestId());

            try {
                long queueWaitNanos = System.nanoTime() - enqueuedAtNanos;
                long queueWaitMs = TimeUnit.NANOSECONDS.toMillis(queueWaitNanos);
                if (queueWaitNanos > queueTimeout.toNanos()) {
                    context.cancel();
                    metrics.recordTimeout("queue");
                    resultFuture.completeExceptionally(new RecognitionTimeoutException(
                            "Task waited in queue for " + queueWaitMs + "ms, exceeding queue timeout"));
                    return;
                }
                context.checkDeadline();

                T value = task.execute(queueWaitMs);
                resultFuture.complete(value);
            } catch (Throwable ex) {
                resultFuture.completeExceptionally(ex);
            } finally {
                if (previousMdc != null) {
                    MDC.setContextMap(previousMdc);
                } else {
                    MDC.clear();
                }
            }
        };

        try {
            workerPool.execute(work);
        } catch (RejectedExecutionException ex) {
            metrics.recordRejected();
            return CompletableFuture.failedFuture(
                    new ServiceBusyException("Recognition queue is full, please retry with backoff", ex));
        }

        long queueDeadlineNanos = Math.min(queueTimeout.toNanos(), remainingNanos);
        ScheduledFuture<?> queueTimer = watchdog.schedule(() -> {
            if (started.compareAndSet(false, true)) {
                workerPool.remove(work);
                context.cancel();
                metrics.recordTimeout("queue");
                resultFuture.completeExceptionally(
                        new RecognitionTimeoutException("Recognition task timed out while waiting in queue"));
            }
        }, Math.max(1L, queueDeadlineNanos), TimeUnit.NANOSECONDS);

        ScheduledFuture<?> requestTimer = watchdog.schedule(() -> {
            if (!resultFuture.isDone()) {
                context.cancel();
                metrics.recordTimeout("execution");
                resultFuture.completeExceptionally(
                        new RecognitionTimeoutException("Recognition request exceeded timeout"));
            }
        }, Math.max(1L, remainingNanos), TimeUnit.NANOSECONDS);

        resultFuture.whenComplete((ignored, throwable) -> {
            queueTimer.cancel(false);
            requestTimer.cancel(false);
            if (resultFuture.isCancelled()) {
                context.cancel();
            }
        });

        return resultFuture;
    }

    public void stopAccepting() {
        accepting.set(false);
    }

    public boolean drainAndShutdown(Duration timeout) {
        accepting.set(false);
        // Cancel tasks still sitting in the queue so workers only finish in-flight runs
        for (Runnable queued : workerPool.getQueue().toArray(Runnable[]::new)) {
            workerPool.remove(queued);
        }
        workerPool.shutdown();
        try {
            boolean terminated = workerPool.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!terminated) {
                log.warn("ASR worker pool did not terminate within {}ms; active={}",
                        timeout.toMillis(), workerPool.getActiveCount());
            }
            return terminated;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            watchdog.shutdownNow();
        }
    }

    @Override
    public int activeTasks() {
        return workerPool.getActiveCount();
    }

    @Override
    public int queuedTasks() {
        return workerPool.getQueue().size();
    }

    public int queueRemainingCapacity() {
        return workerPool.getQueue().remainingCapacity();
    }

    @Override
    public void close() {
        drainAndShutdown(Duration.ofSeconds(10));
    }
}
