package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class FeatureExtractionException extends AsrException {
    public FeatureExtractionException(String message) {
        super(AsrErrorCode.INFERENCE_FAILED, message);
    }

    public FeatureExtractionException(String message, Throwable cause) {
        super(AsrErrorCode.INFERENCE_FAILED, message, cause);
    }
}
