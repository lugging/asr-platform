package com.example.asr.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamSegment;
import com.example.asr.web.ws.StreamMessageCodec;
import com.example.asr.web.ws.StreamMessageCodec.InboundFrameKind;
import com.example.asr.web.ws.StreamMessageCodec.ParsedTextFrame;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StreamMessageCodecTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final StreamMessageCodec codec = new StreamMessageCodec(mapper);

    @ParameterizedTest
    @ValueSource(strings = {"Done", "done", "DONE", "  Done \n"})
    void parsesDoneCaseInsensitively(String raw) {
        ParsedTextFrame frame = codec.parseTextFrame(raw, 16000, StreamSampleFormat.INT16);
        assertThat(frame.kind()).isEqualTo(InboundFrameKind.DONE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\r\n"})
    void treatsEmptyOrBlankFramesAsHeartbeat(String raw) {
        ParsedTextFrame frame = codec.parseTextFrame(raw, 16000, StreamSampleFormat.INT16);
        assertThat(frame.kind()).isEqualTo(InboundFrameKind.HEARTBEAT);
    }

    @Test
    void parsesValidConfigFramesWithDefaultsAndOverrides() {
        ParsedTextFrame rateOnly = codec.parseTextFrame("{\"sample_rate\": 8000}", 16000, StreamSampleFormat.INT16);
        assertThat(rateOnly.kind()).isEqualTo(InboundFrameKind.CONFIG);
        assertThat(rateOnly.sampleRate()).isEqualTo(8000);
        assertThat(rateOnly.sampleFormat()).isEqualTo(StreamSampleFormat.INT16);

        ParsedTextFrame full = codec.parseTextFrame(
                "{\"type\":\"config\",\"sample_rate\":48000,\"sample_format\":\"float32\"}",
                16000,
                StreamSampleFormat.INT16);
        assertThat(full.sampleRate()).isEqualTo(48000);
        assertThat(full.sampleFormat()).isEqualTo(StreamSampleFormat.FLOAT32);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"sample_rate\":\"8000\"}",
        "{\"sample_rate\":8000.5}",
        "{\"sample_rate\":true}",
        "{\"sample_rate\":null}",
        "{\"sample_rate\":0}",
        "{\"sample_rate\":7999}",
        "{\"sample_rate\":384001}"
    })
    void rejectsInvalidSampleRateWithBadConfig(String json) {
        assertThatThrownBy(() -> codec.parseTextFrame(json, 16000, StreamSampleFormat.INT16))
                .isInstanceOf(StreamProtocolException.class)
                .satisfies(ex -> {
                    StreamProtocolException spe = (StreamProtocolException) ex;
                    assertThat(spe.wireCode()).isEqualTo("bad_config");
                    assertThat(spe.closeCode()).isEqualTo(1003);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"sample_format\":\"int8\"}",
        "{\"sample_format\":\"INT16\"}",
        "{\"sample_format\":16}",
        "{\"sample_format\":null}",
        "{\"sample_format\":\"pcm\"}"
    })
    void rejectsInvalidSampleFormatWithBadConfig(String json) {
        assertThatThrownBy(() -> codec.parseTextFrame(json, 16000, StreamSampleFormat.INT16))
                .isInstanceOf(StreamProtocolException.class)
                .satisfies(ex -> {
                    StreamProtocolException spe = (StreamProtocolException) ex;
                    assertThat(spe.wireCode()).isEqualTo("bad_config");
                    assertThat(spe.closeCode()).isEqualTo(1003);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"hello", "[1,2]", "\"Done\"", "{\"type\":\"start\"}", "{\"type\":5}"})
    void rejectsUnsupportedTextMessagesWithBadMessage(String raw) {
        assertThatThrownBy(() -> codec.parseTextFrame(raw, 16000, StreamSampleFormat.INT16))
                .isInstanceOf(StreamProtocolException.class)
                .satisfies(ex -> {
                    StreamProtocolException spe = (StreamProtocolException) ex;
                    assertThat(spe.wireCode()).isEqualTo("bad_message");
                    assertThat(spe.closeCode()).isEqualTo(1003);
                });
    }

    @Test
    void encodesAllServerMessagesWithRequiredFieldsAndSnakeCaseKeys() throws Exception {
        JsonNode ready = mapper.readTree(codec.encodeEvent(
                StreamEvent.ready("b2f5d6357f507429", 8000, StreamSampleFormat.INT16)));
        assertThat(ready.get("type").asText()).isEqualTo("ready");
        assertThat(ready.get("text").asText()).isEmpty();
        assertThat(ready.get("segment").asInt()).isEqualTo(0);
        assertThat(ready.get("is_final").asBoolean()).isFalse();
        assertThat(ready.get("session_id").asText()).isEqualTo("b2f5d6357f507429");
        assertThat(ready.get("sample_rate").asInt()).isEqualTo(8000);
        assertThat(ready.get("sample_format").asText()).isEqualTo("int16");

        JsonNode complete = mapper.readTree(codec.encodeEvent(
                StreamEvent.complete(1, "第二句", "2636df70c4d9dbae", 12.7654,
                        List.of(new StreamSegment(0, "第一句"), new StreamSegment(1, "第二句")))));
        assertThat(complete.get("type").asText()).isEqualTo("complete");
        assertThat(complete.get("is_final").asBoolean()).isTrue();
        assertThat(complete.get("duration").asDouble()).isEqualTo(12.765);
        assertThat(complete.get("segments")).hasSize(2);
    }
}
