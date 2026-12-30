package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class ModelLoadException extends AsrException {
    public ModelLoadException(String message) {
        super(AsrErrorCode.MODEL_NOT_READY, message);
    }

    public ModelLoadException(String message, Throwable cause) {
        super(AsrErrorCode.MODEL_NOT_READY, message, cause);
    }
}
