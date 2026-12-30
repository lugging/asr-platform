package com.example.asr.boot.metrics;

import com.example.asr.application.metrics.AsrMetricsRecorder;
import com.example.asr.application.port.output.ModelReadinessPort;
import com.example.asr.application.scheduler.BoundedRecognitionScheduler;
import com.example.asr.core.error.AsrErrorCode;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.core.model.StageTimings;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class MicrometerAsrMetricsRecorder implements AsrMetricsRecorder {

    private final MeterRegistry registry;
    private final Timer requestTimerSuccess;
    private final Timer inferenceTimer;
    private final Timer featureTimer;
    private final Timer queueWaitTimer;
    private final DistributionSummary rtfSummary;
    private final DistributionSummary pureInferenceRtfSummary;
    private final Counter rejectedCounter;

    public MicrometerAsrMetricsRecorder(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.requestTimerSuccess = Timer.builder("asr_request_duration_seconds")
                .description("End-to-end ASR request latency")
                .tag("status", "SUCCESS")
                .register(registry);
        this.inferenceTimer = Timer.builder("asr_inference_duration_seconds")
                .description("ONNX Runtime Paraformer inference latency")
                .register(registry);
        this.featureTimer = Timer.builder("asr_feature_duration_seconds")
                .description("Acoustic Fbank+LFR+CMVN extraction latency")
                .register(registry);
        this.queueWaitTimer = Timer.builder("asr_queue_wait_seconds")
                .description("Time spent waiting in bounded recognition queue")
                .register(registry);
        this.rtfSummary = DistributionSummary.builder("asr_rtf")
                .description("End-to-end Real Time Factor (processingTime / audioDuration)")
                .register(registry);
        this.pureInferenceRtfSummary = DistributionSummary.builder("asr_inference_rtf")
                .description("Pure inference Real Time Factor (onnxInferenceTime / audioDuration)")
                .register(registry);
        this.rejectedCounter = Counter.builder("asr_rejected_total")
                .description("Total rejected recognition tasks due to queue full or draining")
                .register(registry);
    }

    public void bindRuntimeGauges(BoundedRecognitionScheduler scheduler, ModelReadinessPort readinessPort) {
        Gauge.builder("asr_queue_size", scheduler, BoundedRecognitionScheduler::queuedTasks)
                .description("Current queued ASR recognition tasks")
                .register(registry);
        Gauge.builder("asr_active_tasks", scheduler, BoundedRecognitionScheduler::activeTasks)
                .description("Currently executing ASR worker tasks")
                .register(registry);
        Gauge.builder("asr_model_ready", readinessPort, port -> port.isReady() ? 1.0d : 0.0d)
                .description("1 if ASR model is READY for traffic, 0 otherwise")
                .register(registry);
    }

    @Override
    public void recordSuccess(RecognitionResult result) {
        Counter.builder("asr_requests_total")
                .tag("status", "SUCCESS")
                .tag("code", AsrErrorCode.SUCCESS.code())
                .register(registry)
                .increment();

        StageTimings timings = result.timings();
        requestTimerSuccess.record(timings.totalMs(), TimeUnit.MILLISECONDS);
        inferenceTimer.record(timings.onnxInferenceMs(), TimeUnit.MILLISECONDS);
        featureTimer.record(timings.featureExtractMs(), TimeUnit.MILLISECONDS);
        queueWaitTimer.record(timings.queueWaitMs(), TimeUnit.MILLISECONDS);

        if (result.audioDurationMs() > 0L) {
            rtfSummary.record(result.rtf());
            double pureRtf = (double) timings.onnxInferenceMs() / (double) result.audioDurationMs();
            pureInferenceRtfSummary.record(pureRtf);
        }
    }

    @Override
    public void recordFailure(AsrErrorCode errorCode, long elapsedMs) {
        Counter.builder("asr_requests_total")
                .tag("status", "ERROR")
                .tag("code", errorCode.code())
                .register(registry)
                .increment();
        Timer.builder("asr_request_duration_seconds")
                .tag("status", "ERROR")
                .register(registry)
                .record(Math.max(0L, elapsedMs), TimeUnit.MILLISECONDS);
    }

    @Override
    public void recordRejected() {
        rejectedCounter.increment();
    }

    @Override
    public void recordTimeout(String phase) {
        Counter.builder("asr_timeout_total")
                .tag("phase", phase)
                .register(registry)
                .increment();
    }
}
