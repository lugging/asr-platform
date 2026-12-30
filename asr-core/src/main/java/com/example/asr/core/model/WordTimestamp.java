package com.example.asr.core.model;

import java.util.Objects;

public record WordTimestamp(
        String token,
        long startMs,
        long endMs
) {
    public WordTimestamp {
        Objects.requireNonNull(token, "token must not be null");
        if (startMs < 0 || endMs < startMs) {
            throw new IllegalArgumentException("Invalid timestamp range: [" + startMs + ", " + endMs + "]");
        }
    }
}
