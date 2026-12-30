package com.example.asr.client;

import com.example.asr.core.stream.StreamSegment;
import java.util.List;
import java.util.Objects;

/**
 * Aggregated result returned when a WebSocket recognition stream completes (`complete` + close 1000).
 */
public record ClientTranscriptResult(
        String sessionId,
        String fullText,
        List<StreamSegment> segments,
        double durationSeconds,
        int closeCode,
        boolean compatDoneReceived,
        int reconnectCount
) {

    public ClientTranscriptResult {
        Objects.requireNonNull(fullText, "fullText must not be null");
        segments = segments == null ? List.of() : List.copyOf(segments);
    }
}
