package com.example.asr.paraformer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Pure-Java minimal ONNX protobuf builder (zero external dependencies) that produces a genuine
 * ONNX graph executable by Microsoft ONNX Runtime (`OrtSession.run`).
 *
 * Graph contract matches offline Paraformer:
 * - Input `speech`: FLOAT [B, T, 560]
 * - Input `speech_lengths`: INT32 [B]
 * - Output `logits`: FLOAT [B, 3, 6]  (via MatMul(Slice(speech, 0:3), W) + Bias -> deterministic tokens [3, 4, 5])
 * - Output `token_num`: INT32 [B]     (via Identity / Min(speech_lengths, 3))
 */
public final class SyntheticOnnxBundleBuilder {

    private SyntheticOnnxBundleBuilder() {}

    public static void writeSyntheticParaformerBundle(Path dir) throws IOException {
        Files.createDirectories(dir);

        byte[] onnxBytes = buildParaformerCompatibleOnnxModel(560, 6);
        Files.write(dir.resolve("model.onnx"), onnxBytes);

        // Vocabulary: 0=<blank>, 1=<s>, 2=</s>, 3=你, 4=好, 5=世界
        String tokensJson = "[\"<blank>\", \"<s>\", \"</s>\", \"你\", \"好\", \"世界\"]";
        Files.writeString(dir.resolve("tokens.json"), tokensJson, StandardCharsets.UTF_8);

        // Kaldi-style am.mvn with 560 dims (shift=0.0, rescale=1.0)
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
        String amMvn = "<Nnet>\n"
                + "<Splice> 560 560\n"
                + "[ 0 ]\n"
                + "<AddShift> 560 560\n"
                + "<LearnRateCoef> 0 [ " + zeros + " ]\n"
                + "<Rescale> 560 560\n"
                + "<LearnRateCoef> 0 [ " + ones + " ]\n"
                + "</Nnet>\n";
        Files.writeString(dir.resolve("am.mvn"), amMvn, StandardCharsets.UTF_8);

        String configYaml = """
                frontend_conf:
                  fs: 16000
                  lfr_m: 7
                  lfr_n: 6
                model_conf:
                  predictor_bias: 0
                """;
        Files.writeString(dir.resolve("config.yaml"), configYaml, StandardCharsets.UTF_8);
    }

    /**
     * Encodes an ONNX ModelProto (ir_version=8, opset=13):
     *   proj = MatMul(speech, W_zero[560, 6])   -> [B, T, 6] of zeros
     *   logits = Add(proj, bias[1, 1, 6])       -> [B, T, 6] where index 3 ("你") has max score
     *   token_num = Identity(speech_lengths)    -> [B] INT32
     */
    public static byte[] buildParaformerCompatibleOnnxModel(int featureDim, int vocabSize) {
        // Initializer 1: W_zero float [featureDim, vocabSize] = all 0.0f
        byte[] wTensor = buildFloatTensorProto("W_zero", new long[]{featureDim, vocabSize}, new float[featureDim * vocabSize]);

        // Initializer 2: bias float [1, 1, vocabSize] with peak at token index 3 ("你")
        float[] biasValues = new float[vocabSize];
        biasValues[3] = 10.0f;
        byte[] biasTensor = buildFloatTensorProto("logit_bias", new long[]{1, 1, vocabSize}, biasValues);

        // Node 1: MatMul(speech, W_zero) -> proj_out
        byte[] matMulNode = buildNodeProto("MatMul", new String[]{"speech", "W_zero"}, new String[]{"proj_out"}, "n_matmul");
        // Node 2: Add(proj_out, logit_bias) -> logits
        byte[] addNode = buildNodeProto("Add", new String[]{"proj_out", "logit_bias"}, new String[]{"logits"}, "n_add");
        // Node 3: Identity(speech_lengths) -> token_num
        byte[] idNode = buildNodeProto("Identity", new String[]{"speech_lengths"}, new String[]{"token_num"}, "n_len");

        // ValueInfos (FLOAT=1, INT32=6)
        byte[] speechInput = buildValueInfoProto("speech", 1, new Object[]{"B", "T", featureDim});
        byte[] lenInput = buildValueInfoProto("speech_lengths", 6, new Object[]{"B"});
        byte[] logitsOutput = buildValueInfoProto("logits", 1, new Object[]{"B", "T", vocabSize});
        byte[] tokenNumOutput = buildValueInfoProto("token_num", 6, new Object[]{"B"});

        // GraphProto: node=1, name=2, initializer=5, input=11, output=12
        ProtoWriter graph = new ProtoWriter();
        graph.writeBytesField(1, matMulNode);
        graph.writeBytesField(1, addNode);
        graph.writeBytesField(1, idNode);
        graph.writeStringField(2, "paraformer_test_graph");
        graph.writeBytesField(5, wTensor);
        graph.writeBytesField(5, biasTensor);
        graph.writeBytesField(11, speechInput);
        graph.writeBytesField(11, lenInput);
        graph.writeBytesField(12, logitsOutput);
        graph.writeBytesField(12, tokenNumOutput);

        // OperatorSetIdProto: domain=1 (""), version=2 (13)
        ProtoWriter opset = new ProtoWriter();
        opset.writeStringField(1, "");
        opset.writeVarintField(2, 13L);

        // ModelProto: ir_version=1 (8), producer_name=2, graph=7, opset_import=8
        ProtoWriter model = new ProtoWriter();
        model.writeVarintField(1, 8L);
        model.writeStringField(2, "asr-platform-test");
        model.writeBytesField(7, graph.toByteArray());
        model.writeBytesField(8, opset.toByteArray());
        return model.toByteArray();
    }

    private static byte[] buildFloatTensorProto(String name, long[] dims, float[] values) {
        // TensorProto: dims=1 (repeated int64), data_type=2 (FLOAT=1), name=8, raw_data=9
        ProtoWriter w = new ProtoWriter();
        for (long d : dims) {
            w.writeVarintField(1, d);
        }
        w.writeVarintField(2, 1L);
        w.writeStringField(8, name);
        ByteBuffer raw = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : values) {
            raw.putFloat(v);
        }
        w.writeBytesField(9, raw.array());
        return w.toByteArray();
    }

    private static byte[] buildNodeProto(String opType, String[] inputs, String[] outputs, String name) {
        // NodeProto: input=1, output=2, name=3, op_type=4
        ProtoWriter w = new ProtoWriter();
        for (String in : inputs) {
            w.writeStringField(1, in);
        }
        for (String out : outputs) {
            w.writeStringField(2, out);
        }
        w.writeStringField(3, name);
        w.writeStringField(4, opType);
        return w.toByteArray();
    }

    private static byte[] buildValueInfoProto(String name, int elemType, Object[] dims) {
        // TensorShapeProto: dim=1 (Dimension: dim_value=1, dim_param=2)
        ProtoWriter shape = new ProtoWriter();
        for (Object d : dims) {
            ProtoWriter dim = new ProtoWriter();
            if (d instanceof Number n) {
                dim.writeVarintField(1, n.longValue());
            } else {
                dim.writeStringField(2, d.toString());
            }
            shape.writeBytesField(1, dim.toByteArray());
        }
        // TypeProto.Tensor: elem_type=1, shape=2
        ProtoWriter tensorType = new ProtoWriter();
        tensorType.writeVarintField(1, elemType);
        tensorType.writeBytesField(2, shape.toByteArray());
        // TypeProto: tensor_type=1
        ProtoWriter typeProto = new ProtoWriter();
        typeProto.writeBytesField(1, tensorType.toByteArray());
        // ValueInfoProto: name=1, type=2
        ProtoWriter vi = new ProtoWriter();
        vi.writeStringField(1, name);
        vi.writeBytesField(2, typeProto.toByteArray());
        return vi.toByteArray();
    }

    private static final class ProtoWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        void writeVarintField(int fieldNumber, long value) {
            writeRawVarint((long) fieldNumber << 3);
            writeRawVarint(value);
        }

        void writeStringField(int fieldNumber, String value) {
            writeBytesField(fieldNumber, value.getBytes(StandardCharsets.UTF_8));
        }

        void writeBytesField(int fieldNumber, byte[] bytes) {
            writeRawVarint(((long) fieldNumber << 3) | 2L);
            writeRawVarint(bytes.length);
            out.writeBytes(bytes);
        }

        private void writeRawVarint(long value) {
            long v = value;
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }
    }
}
