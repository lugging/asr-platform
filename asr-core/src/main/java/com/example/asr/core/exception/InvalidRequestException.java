package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class InvalidRequestException extends AsrException {
    public InvalidRequestException(String message) {
        super(AsrErrorCode.INVALID_REQUEST, message);
    }

    public InvalidRequestException(String message, Throwable cause) {
        super(AsrErrorCode.INVALID_REQUEST, message, cause);
    }
}
