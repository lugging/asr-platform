package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class UnsupportedCapabilityException extends AsrException {
    public UnsupportedCapabilityException(String message) {
        super(AsrErrorCode.UNSUPPORTED_CAPABILITY, message);
    }
}
