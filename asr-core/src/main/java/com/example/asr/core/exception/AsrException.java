package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;
import java.util.Objects;

public abstract class AsrException extends RuntimeException {

    private final AsrErrorCode errorCode;

    protected AsrException(AsrErrorCode errorCode, String message) {
        super(message == null || message.isBlank() ? errorCode.defaultMessage() : message);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    protected AsrException(AsrErrorCode errorCode, String message, Throwable cause) {
        super(message == null || message.isBlank() ? errorCode.defaultMessage() : message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public AsrErrorCode errorCode() {
        return errorCode;
    }
}
