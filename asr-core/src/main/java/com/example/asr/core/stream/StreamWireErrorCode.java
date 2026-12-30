package com.example.asr.core.stream;

/**
 * WebSocket error codes and corresponding RFC 6455 close codes defined in API.md section 5.
 */
public enum StreamWireErrorCode {
    BAD_CONFIG("bad_config", 1003),
    BAD_MESSAGE("bad_message", 1003),
    BAD_AUDIO("bad_audio", 1003),
    UNAUTHORIZED("unauthorized", 1008),
    MESSAGE_TOO_BIG("message_too_big", 1009),
    DECODE_ERROR("decode_error", 1011),
    DECODE_TIMEOUT("decode_timeout", 1011),
    SERVER_BUSY("server_busy", 1013);

    private final String wireCode;
    private final int closeCode;

    StreamWireErrorCode(String wireCode, int closeCode) {
        this.wireCode = wireCode;
        this.closeCode = closeCode;
    }

    public String wireCode() {
        return wireCode;
    }

    public int closeCode() {
        return closeCode;
    }

    public boolean isProtocolError() {
        return closeCode == 1003 || closeCode == 1009;
    }

    public boolean isDecodeError() {
        return closeCode == 1011;
    }
}
