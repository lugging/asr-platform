package com.example.asr.web.ws;

import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamSegment;
import com.example.asr.core.stream.StreamWireErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;

/**
 * Encodes and decodes JSON wire frames strictly adhering to API.md sections 3, 4 and 5.
 */
public final class StreamMessageCodec {

    private final ObjectMapper mapper;

    public StreamMessageCodec(ObjectMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    public enum InboundFrameKind {
        HEARTBEAT,
        DONE,
        CONFIG
    }

    public record ParsedTextFrame(
            InboundFrameKind kind,
            Integer sampleRate,
            StreamSampleFormat sampleFormat
    ) {}

    public ParsedTextFrame parseTextFrame(
            String rawPayload,
            int defaultSampleRate,
            StreamSampleFormat defaultFormat) {
        if (rawPayload == null || rawPayload.strip().isEmpty()) {
            return new ParsedTextFrame(InboundFrameKind.HEARTBEAT, null, null);
        }
        String trimmed = rawPayload.strip();
        if ("done".equalsIgnoreCase(trimmed)) {
            return new ParsedTextFrame(InboundFrameKind.DONE, null, null);
        }

        JsonNode root;
        try {
            root = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(rawPayload);
        } catch (JsonProcessingException ex) {
            String preview = rawPayload.length() > 80 ? rawPayload.substring(0, 80) : rawPayload;
            throw new StreamProtocolException(
                    StreamWireErrorCode.BAD_MESSAGE,
                    "unsupported text message '" + preview + "'; expected audio bytes, a JSON config or 'Done'",
                    ex);
        }

        if (root == null || !root.isObject()) {
            throw new StreamProtocolException(
                    StreamWireErrorCode.BAD_MESSAGE,
                    "JSON text messages must be objects");
        }

        if (root.has("type")) {
            JsonNode typeNode = root.get("type");
            if (!typeNode.isTextual() || !"config".equals(typeNode.textValue())) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_MESSAGE,
                        "unsupported message type " + typeNode);
            }
        }

        int resolvedRate = defaultSampleRate;
        if (root.has("sample_rate")) {
            JsonNode srNode = root.get("sample_rate");
            // Note: in Jackson, BooleanNode/DoubleNode/TextNode/NullNode all return false for isIntegralNumber()
            if (srNode == null
                    || !srNode.isIntegralNumber()
                    || !srNode.canConvertToInt()
                    || srNode.intValue() < 8000
                    || srNode.intValue() > 384000) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_CONFIG,
                        "sample_rate must be an integer between 8000 and 384000");
            }
            resolvedRate = srNode.intValue();
        }

        StreamSampleFormat resolvedFormat = defaultFormat;
        if (root.has("sample_format")) {
            JsonNode fmtNode = root.get("sample_format");
            if (fmtNode == null || !fmtNode.isTextual()) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_CONFIG,
                        "sample_format must be 'int16' or 'float32'");
            }
            resolvedFormat = StreamSampleFormat.fromWireStrict(fmtNode.textValue());
        }

        return new ParsedTextFrame(InboundFrameKind.CONFIG, resolvedRate, resolvedFormat);
    }

    public String encodeEvent(StreamEvent event) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", event.type());
        node.put("text", event.text());
        node.put("segment", event.segment());
        node.put("is_final", event.isFinal());

        if (event.sessionId() != null) {
            node.put("session_id", event.sessionId());
        }
        if (event.sampleRate() != null) {
            node.put("sample_rate", event.sampleRate());
        }
        if (event.sampleFormat() != null) {
            node.put("sample_format", event.sampleFormat());
        }
        if (event.duration() != null) {
            node.put("duration", event.duration());
        }
        if (event.segments() != null) {
            ArrayNode arr = node.putArray("segments");
            for (StreamSegment seg : event.segments()) {
                ObjectNode segNode = arr.addObject();
                segNode.put("segment", seg.segment());
                segNode.put("text", seg.text());
            }
        }
        if (event.code() != null) {
            node.put("code", event.code());
        }
        if (event.message() != null) {
            node.put("message", event.message());
        }

        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize StreamEvent", ex);
        }
    }
}
