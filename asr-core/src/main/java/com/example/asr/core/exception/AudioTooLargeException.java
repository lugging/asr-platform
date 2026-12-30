package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class AudioTooLargeException extends AsrException {
    public AudioTooLargeException(String message) {
        super(AsrErrorCode.AUDIO_TOO_LARGE, message);
    }
}
