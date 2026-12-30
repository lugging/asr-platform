package com.example.asr.core.stream;

import java.util.List;
import java.util.Objects;

/**
 * Server-to-client WebSocket message model matching API.md section 4.
 * Every message carries `type`, `text`, `segment`, and `is_final`.
 */
public record StreamEvent(
        String type,
        String text,
        int segment,
        boolean isFinal,
        String sessionId,
        Integer sampleRate,
        String sampleFormat,
        Double duration,
        List<StreamSegment> segments,
        String code,
        String message
) {

    public static final String TYPE_READY = "ready";
    public static final String TYPE_PARTIAL = "partial";
    public static final String TYPE_FINAL = "final";
    public static final String TYPE_COMPLETE = "complete";
    public static final String TYPE_ERROR = "error";
    public static final String OFFICIAL_DONE_TEXT = "Done!";

    public StreamEvent {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(text, "text must not be null");
        if (segments != null) {
            segments = List.copyOf(segments);
        }
    }

    public static StreamEvent ready(String sessionId, int sampleRate, StreamSampleFormat format) {
        return new StreamEvent(
                TYPE_READY,
                "",
                0,
                false,
                Objects.requireNonNull(sessionId, "sessionId must not be null"),
                sampleRate,
                format.wireName(),
                null,
                null,
                null,
                null);
    }

    public static StreamEvent partial(int segment, String text) {
        return new StreamEvent(
                TYPE_PARTIAL,
                text,
                segment,
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    public static StreamEvent finalSegment(int segment, String text) {
        return new StreamEvent(
                TYPE_FINAL,
                text,
                segment,
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    public static StreamEvent complete(
            int segment,
            String lastSegmentText,
            String sessionId,
            double durationSeconds,
            List<StreamSegment> segments) {
        double roundedDuration = Math.round(durationSeconds * 1000.0d) / 1000.0d;
        return new StreamEvent(
                TYPE_COMPLETE,
                lastSegmentText == null ? "" : lastSegmentText,
                segment,
                true,
                Objects.requireNonNull(sessionId, "sessionId must not be null"),
                null,
                null,
                roundedDuration,
                segments == null ? List.of() : segments,
                null,
                null);
    }

    public static StreamEvent error(int segment, String code, String message) {
        return new StreamEvent(
                TYPE_ERROR,
                "",
                Math.max(0, segment),
                true,
                null,
                null,
                null,
                null,
                null,
                Objects.requireNonNull(code, "code must not be null"),
                Objects.requireNonNull(message, "message must not be null"));
    }
}
