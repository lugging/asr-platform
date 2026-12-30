package com.example.asr.paraformer.model;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import ai.onnxruntime.ValueInfo;
import com.example.asr.core.exception.ModelLoadException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Inspects and validates the ONNX graph's input/output signatures against Paraformer expectations
 * at startup rather than assuming hardcoded tensor names or integer widths.
 */
public final class ModelContractValidator {

    private static final List<String> SPEECH_CANDIDATES = List.of("speech", "feats", "x");
    private static final List<String> LENGTH_CANDIDATES = List.of("speech_lengths", "feats_lengths", "x_len");
    private static final List<String> LOGITS_CANDIDATES = List.of("logits", "am_scores", "decoder_out");
    private static final List<String> TOKEN_NUM_CANDIDATES = List.of("token_num", "valid_token_lens", "us_cif_peak_num");

    private ModelContractValidator() {}

    public static ModelContract inspectAndValidate(
            OrtSession session,
            int expectedFeatureDim,
            Map<String, String> ioMapping) {
        try {
            Map<String, NodeInfo> inputs = session.getInputInfo();
            Map<String, NodeInfo> outputs = session.getOutputInfo();
            Map<String, String> overrides = ioMapping == null ? Map.of() : ioMapping;

            String speechName = resolveRequiredName(inputs, overrides.get("speech"), SPEECH_CANDIDATES, "speech input");
            TensorInfo speechInfo = requireTensorInfo(inputs.get(speechName), speechName);
            if (speechInfo.type != OnnxJavaType.FLOAT) {
                throw new ModelLoadException("Expected FLOAT tensor for '" + speechName + "', got " + speechInfo.type);
            }
            long[] speechShape = speechInfo.getShape();
            if (speechShape.length != 3) {
                throw new ModelLoadException("Expected rank-3 [B, T, D] speech input, got rank " + speechShape.length);
            }
            if (speechShape[2] > 0 && speechShape[2] != expectedFeatureDim) {
                throw new ModelLoadException("Model speech input featureDim=" + speechShape[2]
                        + " mismatches frontend outputFeatureDim=" + expectedFeatureDim);
            }

            String lengthName = resolveRequiredName(
                    inputs, overrides.get("speech_lengths"), LENGTH_CANDIDATES, "speech_lengths input");
            TensorInfo lengthInfo = requireTensorInfo(inputs.get(lengthName), lengthName);
            if (lengthInfo.type != OnnxJavaType.INT32 && lengthInfo.type != OnnxJavaType.INT64) {
                throw new ModelLoadException("Expected INT32 or INT64 for '" + lengthName + "', got " + lengthInfo.type);
            }

            // Fail explicitly if model requires additional unbound inputs (e.g. mandatory hotword bias_embed)
            if (inputs.size() > 2) {
                for (String inputKey : inputs.keySet()) {
                    if (!inputKey.equals(speechName) && !inputKey.equals(lengthName)) {
                        throw new ModelLoadException("Model requires unsupported extra input tensor: '" + inputKey
                                + "'. Use standard offline Paraformer or provide compatible adapter.");
                    }
                }
            }

            String logitsName = resolveRequiredName(outputs, overrides.get("logits"), LOGITS_CANDIDATES, "logits output");
            TensorInfo logitsInfo = requireTensorInfo(outputs.get(logitsName), logitsName);
            if (logitsInfo.type != OnnxJavaType.FLOAT) {
                throw new ModelLoadException("Expected FLOAT logits output, got " + logitsInfo.type);
            }

            String tokenNumName = resolveRequiredName(
                    outputs, overrides.get("token_num"), TOKEN_NUM_CANDIDATES, "token_num output");
            TensorInfo tokenNumInfo = requireTensorInfo(outputs.get(tokenNumName), tokenNumName);
            if (tokenNumInfo.type != OnnxJavaType.INT32 && tokenNumInfo.type != OnnxJavaType.INT64) {
                throw new ModelLoadException(
                        "Expected INT32 or INT64 token_num output, got " + tokenNumInfo.type);
            }

            Optional<String> usAlphas = outputs.containsKey("us_alphas")
                    ? Optional.of("us_alphas")
                    : Optional.empty();
            Optional<String> usPeaks = outputs.containsKey("us_cif_peak")
                    ? Optional.of("us_cif_peak")
                    : Optional.empty();

            return new ModelContract(
                    speechName,
                    speechInfo.type,
                    expectedFeatureDim,
                    lengthName,
                    lengthInfo.type,
                    logitsName,
                    tokenNumName,
                    usAlphas,
                    usPeaks);
        } catch (OrtException ex) {
            throw new ModelLoadException("Failed to inspect ONNX session input/output info", ex);
        }
    }

    private static String resolveRequiredName(
            Map<String, NodeInfo> nodes,
            String explicitOverride,
            List<String> candidates,
            String role) {
        if (explicitOverride != null && !explicitOverride.isBlank()) {
            if (!nodes.containsKey(explicitOverride)) {
                throw new ModelLoadException(
                        "Configured " + role + " '" + explicitOverride + "' not found in ONNX graph: " + nodes.keySet());
            }
            return explicitOverride;
        }
        for (String candidate : candidates) {
            if (nodes.containsKey(candidate)) {
                return candidate;
            }
        }
        throw new ModelLoadException("Unable to locate " + role + " in ONNX graph nodes: " + nodes.keySet());
    }

    private static TensorInfo requireTensorInfo(NodeInfo nodeInfo, String name) {
        ValueInfo info = nodeInfo.getInfo();
        if (!(info instanceof TensorInfo tensorInfo)) {
            throw new ModelLoadException("Node '" + name + "' is not an OnnxTensor: " + info);
        }
        return tensorInfo;
    }
}
