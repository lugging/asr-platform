package com.example.asr.core.exception;

import com.example.asr.core.error.AsrErrorCode;

public final class ServiceBusyException extends AsrException {
    public ServiceBusyException(String message) {
        super(AsrErrorCode.SERVICE_BUSY, message);
    }

    public ServiceBusyException(String message, Throwable cause) {
        super(AsrErrorCode.SERVICE_BUSY, message, cause);
    }
}
