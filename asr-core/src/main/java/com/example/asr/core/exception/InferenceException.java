package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class InferenceException extends AsrException {
    public InferenceException(String message) {
        super(AsrErrorCode.INFERENCE_FAILED, message);
    }

    public InferenceException(String message, Throwable cause) {
        super(AsrErrorCode.INFERENCE_FAILED, message, cause);
    }
}
