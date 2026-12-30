package com.example.asr.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.application.metrics.AsrMetricsRecorder;
import com.example.asr.application.scheduler.BoundedRecognitionScheduler;
import com.example.asr.core.exception.RecognitionTimeoutException;
import com.example.asr.core.exception.ServiceBusyException;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class BoundedRecognitionSchedulerTest {

    @Test
    void holdsWorkerSlotUntilNativeCleanupCompletesAfterTimeout() throws Exception {
        try (BoundedRecognitionScheduler scheduler = new BoundedRecognitionScheduler(
                1, 1, Duration.ofMillis(500), AsrMetricsRecorder.noop())) {

            CountDownLatch workerEntered = new CountDownLatch(1);
            CountDownLatch allowNativeExit = new CountDownLatch(1);
            CountDownLatch cleanupCompleted = new CountDownLatch(1);
            AtomicBoolean cancelledHookFired = new AtomicBoolean(false);

            RecognitionContext firstCtx = new RecognitionContext("req-timeout", Duration.ofMillis(80));
            firstCtx.onCancel(() -> cancelledHookFired.set(true));

            var timedOutStage = scheduler.submit(firstCtx, queueWaitMs -> {
                workerEntered.countDown();
                try {
                    allowNativeExit.await(5, TimeUnit.SECONDS);
                    return "late-result";
                } finally {
                    cleanupCompleted.countDown();
                }
            });

            assertThat(workerEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // Caller receives timeout quickly while worker is still pinned in "native" call
            assertThatThrownBy(() -> timedOutStage.toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(RecognitionTimeoutException.class);
            assertThat(cancelledHookFired.get()).isTrue();
            assertThat(scheduler.activeTasks()).isEqualTo(1);

            // Fill the single queue slot while worker is still cleaning up
            RecognitionContext queuedCtx = new RecognitionContext("req-queued", Duration.ofSeconds(2));
            var queuedStage = scheduler.submit(queuedCtx, q -> "ok-after-cleanup");

            // Third submission must be rejected because worker=1 is still occupied and queue=1 is full
            RecognitionContext overflowCtx = new RecognitionContext("req-overflow", Duration.ofSeconds(2));
            var rejectedStage = scheduler.submit(overflowCtx, q -> "never");
            assertThatThrownBy(() -> rejectedStage.toCompletableFuture().join())
                    .isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(ServiceBusyException.class);

            // Release the pinned worker and verify the queued task now succeeds cleanly
            allowNativeExit.countDown();
            assertThat(cleanupCompleted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(queuedStage.toCompletableFuture().join()).isEqualTo("ok-after-cleanup");
        }
    }
}
