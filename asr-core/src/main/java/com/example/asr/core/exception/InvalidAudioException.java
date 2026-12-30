package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class InvalidAudioException extends AsrException {
    public InvalidAudioException(String message) {
        super(AsrErrorCode.AUDIO_DECODE_FAILED, message);
    }

    public InvalidAudioException(String message, Throwable cause) {
        super(AsrErrorCode.AUDIO_DECODE_FAILED, message, cause);
    }
}
