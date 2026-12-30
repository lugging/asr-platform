package com.example.asr.application.metrics;

import com.example.asr.core.error.AsrErrorCode;
import com.example.asr.core.model.RecognitionResult;

public interface AsrMetricsRecorder {

    void recordSuccess(RecognitionResult result);

    void recordFailure(AsrErrorCode errorCode, long elapsedMs);

    void recordRejected();

    void recordTimeout(String phase);

    static AsrMetricsRecorder noop() {
        return new AsrMetricsRecorder() {
            @Override
            public void recordSuccess(RecognitionResult result) {}

            @Override
            public void recordFailure(AsrErrorCode errorCode, long elapsedMs) {}

            @Override
            public void recordRejected() {}

            @Override
            public void recordTimeout(String phase) {}
        };
    }
}
