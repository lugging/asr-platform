package com.example.asr.core.stream;

import com.example.asr.core.error.AsrErrorCode;
import com.example.asr.core.exception.AsrException;
import java.util.Objects;

/**
 * Domain exception carrying exact WebSocket wire error code and close code per API.md section 5.
 */
public final class StreamProtocolException extends AsrException {

    private final StreamWireErrorCode wireErrorCode;

    public StreamProtocolException(StreamWireErrorCode wireErrorCode, String message) {
        super(mapToAsrErrorCode(wireErrorCode), message);
        this.wireErrorCode = Objects.requireNonNull(wireErrorCode, "wireErrorCode must not be null");
    }

    public StreamProtocolException(StreamWireErrorCode wireErrorCode, String message, Throwable cause) {
        super(mapToAsrErrorCode(wireErrorCode), message, cause);
        this.wireErrorCode = Objects.requireNonNull(wireErrorCode, "wireErrorCode must not be null");
    }

    public StreamWireErrorCode wireErrorCode() {
        return wireErrorCode;
    }

    public String wireCode() {
        return wireErrorCode.wireCode();
    }

    public int closeCode() {
        return wireErrorCode.closeCode();
    }

    private static AsrErrorCode mapToAsrErrorCode(StreamWireErrorCode wire) {
        if (wire == null) {
            return AsrErrorCode.INVALID_REQUEST;
        }
        return switch (wire) {
            case BAD_CONFIG, BAD_MESSAGE -> AsrErrorCode.INVALID_REQUEST;
            case BAD_AUDIO -> AsrErrorCode.AUDIO_DECODE_FAILED;
            case MESSAGE_TOO_BIG -> AsrErrorCode.AUDIO_TOO_LARGE;
            case SERVER_BUSY -> AsrErrorCode.SERVICE_BUSY;
            case DECODE_TIMEOUT -> AsrErrorCode.RECOGNITION_TIMEOUT;
            case DECODE_ERROR -> AsrErrorCode.INFERENCE_FAILED;
            case UNAUTHORIZED -> AsrErrorCode.INVALID_REQUEST;
        };
    }
}
