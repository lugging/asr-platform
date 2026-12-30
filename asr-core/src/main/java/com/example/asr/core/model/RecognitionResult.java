package com.example.asr.core.model;

import java.util.List;
import java.util.Objects;

public record RecognitionResult(
        String text,
        String modelName,
        String modelVersion,
        long audioDurationMs,
        long processingTimeMs,
        List<WordTimestamp> timestamps,
        StageTimings timings
) {
    public RecognitionResult {
        Objects.requireNonNull(text, "text must not be null");
        Objects.requireNonNull(modelName, "modelName must not be null");
        Objects.requireNonNull(modelVersion, "modelVersion must not be null");
        if (audioDurationMs < 0) {
            throw new IllegalArgumentException("audioDurationMs must be >= 0");
        }
        if (processingTimeMs < 0) {
            throw new IllegalArgumentException("processingTimeMs must be >= 0");
        }
        timestamps = timestamps == null ? List.of() : List.copyOf(timestamps);
        timings = timings == null ? new StageTimings(0, 0, 0, 0, 0, processingTimeMs) : timings;
    }

    public double rtf() {
        if (audioDurationMs <= 0L) {
            return 0.0d;
        }
        return (double) processingTimeMs / (double) audioDurationMs;
    }

    public RecognitionResult withTimings(long totalProcessingMs, StageTimings updatedTimings) {
        return new RecognitionResult(
                text,
                modelName,
                modelVersion,
                audioDurationMs,
                totalProcessingMs,
                timestamps,
                updatedTimings);
    }
}
