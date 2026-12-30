package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class UnsupportedAudioFormatException extends AsrException {
    public UnsupportedAudioFormatException(String message) {
        super(AsrErrorCode.UNSUPPORTED_AUDIO_FORMAT, message);
    }

    public UnsupportedAudioFormatException(String message, Throwable cause) {
        super(AsrErrorCode.UNSUPPORTED_AUDIO_FORMAT, message, cause);
    }
}
