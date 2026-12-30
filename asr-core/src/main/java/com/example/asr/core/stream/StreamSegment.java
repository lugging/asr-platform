package com.example.asr.core.stream;

import java.util.Objects;

/**
 * Finalized utterance segment entry inside the `complete` message (`segments` array).
 */
public record StreamSegment(int segment, String text) {

    public StreamSegment {
        if (segment < 0) {
            throw new IllegalArgumentException("segment must be >= 0");
        }
        Objects.requireNonNull(text, "text must not be null");
    }
}
