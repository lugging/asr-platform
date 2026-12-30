package com.example.asr.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@AutoConfigureObservability
class AsrBootEndToEndTest {

    @TempDir
    static Path modelRootDir;

    @BeforeAll
    static void prepareVersionedModelBundle() throws IOException {
        Path v1Dir = modelRootDir.resolve("1.0.0");
        Files.createDirectories(v1Dir);
        Files.write(v1Dir.resolve("model.onnx"), buildMinimalOnnxModel(560, 6));
        Files.writeString(
                v1Dir.resolve("tokens.json"),
                "[\"<blank>\", \"<s>\", \"</s>\", \"你\", \"好\", \"世界\"]",
                StandardCharsets.UTF_8);

        StringBuilder zeros = new StringBuilder();
        StringBuilder ones = new StringBuilder();
        for (int i = 0; i < 560; i++) {
            if (i > 0) {
                zeros.append(' ');
                ones.append(' ');
            }
            zeros.append("0.0");
            ones.append("1.0");
        }
        String mvn = "<Nnet>\n<AddShift> 560 560\n<LearnRateCoef> 0 [ " + zeros + " ]\n"
                + "<Rescale> 560 560\n<LearnRateCoef> 0 [ " + ones + " ]\n</Nnet>\n";
        Files.writeString(v1Dir.resolve("am.mvn"), mvn, StandardCharsets.UTF_8);
        Files.writeString(
                v1Dir.resolve("config.yaml"),
                "frontend_conf:\n  fs: 16000\n  lfr_m: 7\n  lfr_n: 6\nmodel_conf:\n  predictor_bias: 0\n",
                StandardCharsets.UTF_8);
    }

    @DynamicPropertySource
    static void registerDynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("asr.model.name", () -> "paraformer-zh");
        registry.add("asr.model.version", () -> "1.0.0");
        registry.add("asr.model.directory", () -> modelRootDir.toString());
        registry.add("asr.model.verify-checksum", () -> "false");
        registry.add("asr.model.warmup-enabled", () -> "true");
    }

    @Autowired
    private MockMvc mockMvc;

    @Test
    void readinessAndLivenessProbesReportUpAfterWarmup() throws Exception {
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void recognizesUploadedWavViaAsyncRestEndpointAndRecordsPrometheusMetrics() throws Exception {
        byte[] wav = buildMono16kWav(8000);
        MockMultipartFile file = new MockMultipartFile("file", "greeting.wav", "audio/wav", wav);

        MvcResult asyncResult = mockMvc.perform(multipart("/api/v1/asr/recognitions")
                        .file(file)
                        .header("X-Request-Id", "req-e2e-0001"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req-e2e-0001"))
                .andExpect(jsonPath("$.code").value("SUCCESS"))
                .andExpect(jsonPath("$.requestId").value("req-e2e-0001"))
                .andExpect(jsonPath("$.data.model").value("paraformer-zh"))
                .andExpect(jsonPath("$.data.modelVersion").value("1.0.0"))
                .andExpect(jsonPath("$.data.audioDurationMs").value(500))
                .andExpect(jsonPath("$.data.text").value("你".repeat(8)));

        String prometheusBody = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(prometheusBody).contains("asr_requests_total");
        assertThat(prometheusBody).contains("asr_rtf");
    }

    @Test
    void returnsExplicit422WhenRequestingUnsupportedCapability() throws Exception {
        byte[] wav = buildMono16kWav(4000);
        MockMultipartFile file = new MockMultipartFile("file", "short.wav", "audio/wav", wav);

        MvcResult asyncResult = mockMvc.perform(multipart("/api/v1/asr/recognitions")
                        .file(file)
                        .param("enableTimestamp", "true"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("ASR_1005"))
                .andExpect(jsonPath("$.retryable").value(false));
    }

    private static byte[] buildMono16kWav(int frames) {
        int dataSize = frames * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(16000);
        buf.putInt(32000);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        for (int i = 0; i < frames; i++) {
            buf.putShort((short) (Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0) * 8000));
        }
        return buf.array();
    }

    private static byte[] buildMinimalOnnxModel(int featureDim, int vocabSize) {
        float[] bias = new float[vocabSize];
        bias[3] = 10.0f;
        byte[] wTensor = tensorProto("W_zero", new long[]{featureDim, vocabSize}, new float[featureDim * vocabSize]);
        byte[] bTensor = tensorProto("logit_bias", new long[]{1, 1, vocabSize}, bias);

        byte[] n1 = nodeProto("MatMul", new String[]{"speech", "W_zero"}, new String[]{"proj"}, "n1");
        byte[] n2 = nodeProto("Add", new String[]{"proj", "logit_bias"}, new String[]{"logits"}, "n2");
        byte[] n3 = nodeProto("Identity", new String[]{"speech_lengths"}, new String[]{"token_num"}, "n3");

        Proto g = new Proto();
        g.bytes(1, n1).bytes(1, n2).bytes(1, n3)
                .str(2, "g")
                .bytes(5, wTensor).bytes(5, bTensor)
                .bytes(11, valueInfo("speech", 1, new Object[]{"B", "T", featureDim}))
                .bytes(11, valueInfo("speech_lengths", 6, new Object[]{"B"}))
                .bytes(12, valueInfo("logits", 1, new Object[]{"B", "T", vocabSize}))
                .bytes(12, valueInfo("token_num", 6, new Object[]{"B"}));

        Proto opset = new Proto().str(1, "").varint(2, 13);
        return new Proto().varint(1, 8).str(2, "test").bytes(7, g.arr()).bytes(8, opset.arr()).arr();
    }

    private static byte[] tensorProto(String name, long[] dims, float[] vals) {
        Proto p = new Proto();
        for (long d : dims) {
            p.varint(1, d);
        }
        ByteBuffer raw = ByteBuffer.allocate(vals.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vals) {
            raw.putFloat(v);
        }
        return p.varint(2, 1).str(8, name).bytes(9, raw.array()).arr();
    }

    private static byte[] nodeProto(String op, String[] in, String[] out, String name) {
        Proto p = new Proto();
        for (String s : in) {
            p.str(1, s);
        }
        for (String s : out) {
            p.str(2, s);
        }
        return p.str(3, name).str(4, op).arr();
    }

    private static byte[] valueInfo(String name, int elemType, Object[] dims) {
        Proto shape = new Proto();
        for (Object d : dims) {
            Proto dim = new Proto();
            if (d instanceof Number n) {
                dim.varint(1, n.longValue());
            } else {
                dim.str(2, d.toString());
            }
            shape.bytes(1, dim.arr());
        }
        Proto tt = new Proto().varint(1, elemType).bytes(2, shape.arr());
        Proto tp = new Proto().bytes(1, tt.arr());
        return new Proto().str(1, name).bytes(2, tp.arr()).arr();
    }

    private static final class Proto {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Proto varint(int f, long v) {
            raw((long) f << 3);
            raw(v);
            return this;
        }

        Proto str(int f, String s) {
            return bytes(f, s.getBytes(StandardCharsets.UTF_8));
        }

        Proto bytes(int f, byte[] b) {
            raw(((long) f << 3) | 2L);
            raw(b.length);
            out.writeBytes(b);
            return this;
        }

        private void raw(long v) {
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
        }

        byte[] arr() {
            return out.toByteArray();
        }
    }
}
