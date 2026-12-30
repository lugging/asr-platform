package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class ModelNotReadyException extends AsrException {
    public ModelNotReadyException(String message) {
        super(AsrErrorCode.MODEL_NOT_READY, message);
    }
}
