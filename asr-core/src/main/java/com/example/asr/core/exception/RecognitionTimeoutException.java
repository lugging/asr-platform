package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class RecognitionTimeoutException extends AsrException {
    public RecognitionTimeoutException(String message) {
        super(AsrErrorCode.RECOGNITION_TIMEOUT, message);
    }

    public RecognitionTimeoutException(String message, Throwable cause) {
        super(AsrErrorCode.RECOGNITION_TIMEOUT, message, cause);
    }
}
