package com.example.asr.client;

import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamSegment;
import com.example.asr.core.stream.StreamWireErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Wire encoder/decoder for client-to-server config/audio frames and server-to-client JSON messages.
 */
public final class AsrStreamClientCodec {

    private final ObjectMapper mapper;

    public AsrStreamClientCodec() {
        this(new ObjectMapper());
    }

    public AsrStreamClientCodec(ObjectMapper mapper) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    public String encodeConfigFrame(int sampleRate, StreamSampleFormat format) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "config");
        node.put("sample_rate", sampleRate);
        node.put("sample_format", format.wireName());
        try {
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize config frame", ex);
        }
    }

    public StreamEvent decodeServerEvent(String rawJson) {
        try {
            JsonNode node = mapper.readTree(rawJson);
            if (node == null || !node.isObject()) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_MESSAGE,
                        "Expected JSON object from server, got: " + rawJson);
            }
            String type = node.path("type").asText("");
            String text = node.path("text").asText("");
            int segment = node.path("segment").asInt(0);
            boolean isFinal = node.path("is_final").asBoolean(false);
            String sessionId = node.hasNonNull("session_id") ? node.get("session_id").asText() : null;
            Integer sampleRate = node.hasNonNull("sample_rate") ? node.get("sample_rate").asInt() : null;
            String sampleFormat = node.hasNonNull("sample_format") ? node.get("sample_format").asText() : null;
            Double duration = node.hasNonNull("duration") ? node.get("duration").asDouble() : null;
            String code = node.hasNonNull("code") ? node.get("code").asText() : null;
            String message = node.hasNonNull("message") ? node.get("message").asText() : null;

            List<StreamSegment> segments = null;
            if (node.has("segments") && node.get("segments").isArray()) {
                segments = new ArrayList<>();
                for (JsonNode segNode : node.get("segments")) {
                    segments.add(new StreamSegment(
                            segNode.path("segment").asInt(0),
                            segNode.path("text").asText("")));
                }
            }

            return new StreamEvent(
                    type,
                    text,
                    segment,
                    isFinal,
                    sessionId,
                    sampleRate,
                    sampleFormat,
                    duration,
                    segments,
                    code,
                    message);
        } catch (JsonProcessingException ex) {
            throw new StreamProtocolException(
                    StreamWireErrorCode.BAD_MESSAGE,
                    "Malformed JSON message from server",
                    ex);
        }
    }

    public static byte[] shortsToLittleEndianBytes(short[] samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }
        return buf.array();
    }

    public static byte[] floatsToLittleEndianBytes(float[] samples) {
        ByteBuffer buf = ByteBuffer.allocate(samples.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float f : samples) {
            buf.putFloat(f);
        }
        return buf.array();
    }
}
