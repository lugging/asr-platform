package com.example.asr.core.model;

import java.util.List;
import java.util.Objects;

public record StageTimings(
        long queueWaitMs,
        long audioDecodeMs,
        long featureExtractMs,
        long onnxInferenceMs,
        long postProcessMs,
        long totalMs
) {
    public static StageTimings ofInference(
            long featureExtractMs,
            long onnxInferenceMs,
            long postProcessMs) {
        return new StageTimings(
                0L,
                0L,
                Math.max(0L, featureExtractMs),
                Math.max(0L, onnxInferenceMs),
                Math.max(0L, postProcessMs),
                Math.max(0L, featureExtractMs + onnxInferenceMs + postProcessMs));
    }

    public StageTimings withOrchestration(long queueWaitMs, long audioDecodeMs, long totalMs) {
        return new StageTimings(
                Math.max(0L, queueWaitMs),
                Math.max(0L, audioDecodeMs),
                featureExtractMs,
                onnxInferenceMs,
                postProcessMs,
                Math.max(0L, totalMs));
    }
}
