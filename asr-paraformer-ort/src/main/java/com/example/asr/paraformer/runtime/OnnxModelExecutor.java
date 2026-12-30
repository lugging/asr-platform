package com.example.asr.paraformer.runtime;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.exception.InferenceException;
import com.example.asr.core.exception.RecognitionTimeoutException;
import com.example.asr.paraformer.decoder.TokenPrediction;
import com.example.asr.paraformer.frontend.FeatureBatch;
import com.example.asr.paraformer.model.ModelContract;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Request-isolated ONNX execution adapter:
 * - Allocates per-request OnnxTensor inputs and RunOptions
 * - Registers RunOptions#setTerminate(true) with RecognitionContext cancellation
 * - Extracts argmax token IDs directly from direct FloatBuffer before OrtSession.Result closes
 * - Never leaks OnnxValue/OnnxTensor references outside this method
 */
public final class OnnxModelExecutor {

    private final OnnxModelRuntime runtime;
    private final ModelContract contract;

    public OnnxModelExecutor(OnnxModelRuntime runtime, ModelContract contract) {
        this.runtime = Objects.requireNonNull(runtime, "runtime must not be null");
        this.contract = Objects.requireNonNull(contract, "contract must not be null");
    }

    public ModelContract contract() {
        return contract;
    }

    public TokenPrediction infer(FeatureBatch features, RecognitionContext context) {
        Objects.requireNonNull(features, "features must not be null");
        Objects.requireNonNull(context, "context must not be null");

        if (features.isEmpty()) {
            return TokenPrediction.empty();
        }
        context.checkDeadline();

        OrtEnvironment env = runtime.environment();
        AtomicBoolean runActive = new AtomicBoolean(true);

        try (OnnxModelRuntime.SessionLease lease = runtime.acquireSessionLease();
             OnnxTensor speechTensor = OnnxTensor.createTensor(env, features.buffer().slice(), features.shape());
             OnnxTensor lengthTensor = createLengthTensor(env, features.lengths(), contract.lengthInputType());
             OrtSession.RunOptions runOptions = new OrtSession.RunOptions()) {

            runOptions.setRunTag(context.requestId());

            try (RecognitionContext.CancellationHandle ignored = context.onCancel(() -> {
                if (runActive.get()) {
                    try {
                        runOptions.setTerminate(true);
                    } catch (OrtException ignoredEx) {
                        // Best-effort native termination signal
                    }
                }
            })) {
                context.checkDeadline();

                Map<String, OnnxTensor> inputs = Map.of(
                        contract.speechInputName(), speechTensor,
                        contract.lengthInputName(), lengthTensor);
                Set<String> requestedOutputs = Set.of(
                        contract.logitsOutputName(),
                        contract.tokenNumOutputName());

                try (OrtSession.Result result = lease.session().run(inputs, requestedOutputs, runOptions)) {
                    runActive.set(false);
                    context.checkDeadline();
                    return extractArgmaxPrediction(result);
                }
            } finally {
                runActive.set(false);
            }
        } catch (RecognitionTimeoutException ex) {
            throw ex;
        } catch (OrtException ex) {
            if (context.isCancelled() || context.isExpired()) {
                throw new RecognitionTimeoutException(
                        "Native ONNX inference terminated due to request timeout: " + context.requestId(), ex);
            }
            throw new InferenceException("ONNX Runtime execution failed for Paraformer model", ex);
        }
    }

    private OnnxTensor createLengthTensor(OrtEnvironment env, int[] lengths, OnnxJavaType expectedType)
            throws OrtException {
        long[] shape = new long[]{lengths.length};
        if (expectedType == OnnxJavaType.INT64) {
            long[] asLong = new long[lengths.length];
            for (int i = 0; i < lengths.length; i++) {
                asLong[i] = lengths[i];
            }
            return OnnxTensor.createTensor(env, LongBuffer.wrap(asLong), shape);
        }
        return OnnxTensor.createTensor(env, IntBuffer.wrap(lengths), shape);
    }

    private TokenPrediction extractArgmaxPrediction(OrtSession.Result result) {
        OnnxValue logitsVal = result.get(contract.logitsOutputName())
                .orElseThrow(() -> new InferenceException("Missing logits output: " + contract.logitsOutputName()));
        OnnxValue tokenNumVal = result.get(contract.tokenNumOutputName())
                .orElseThrow(() -> new InferenceException("Missing token_num output: " + contract.tokenNumOutputName()));

        if (!(logitsVal instanceof OnnxTensor logitsTensor) || !(tokenNumVal instanceof OnnxTensor tokenNumTensor)) {
            throw new InferenceException("Unexpected non-tensor outputs from Paraformer graph");
        }

        int validTokens = readFirstScalarInt(tokenNumTensor);
        if (validTokens <= 0) {
            return TokenPrediction.empty();
        }

        TensorInfo logitsInfo = logitsTensor.getInfo();
        long[] shape = logitsInfo.getShape();
        if (shape.length != 3) {
            throw new InferenceException("Expected rank-3 logits [B, N, V], got rank " + shape.length);
        }
        int seqLen = (int) shape[1];
        int vocabSize = (int) shape[2];
        int steps = Math.min(validTokens, seqLen);
        if (steps <= 0 || vocabSize <= 0) {
            return TokenPrediction.empty();
        }

        FloatBuffer floatBuf = logitsTensor.getFloatBuffer();
        if (floatBuf == null) {
            throw new InferenceException("Unable to read FloatBuffer from logits tensor");
        }

        int[] tokenIds = new int[steps];
        for (int t = 0; t < steps; t++) {
            int rowStart = t * vocabSize;
            int bestIdx = 0;
            float bestScore = floatBuf.get(rowStart);
            for (int v = 1; v < vocabSize; v++) {
                float score = floatBuf.get(rowStart + v);
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = v;
                }
            }
            tokenIds[t] = bestIdx;
        }
        return new TokenPrediction(tokenIds, steps);
    }

    private static int readFirstScalarInt(OnnxTensor tensor) {
        IntBuffer intBuf = tensor.getIntBuffer();
        if (intBuf != null && intBuf.remaining() > 0) {
            return intBuf.get(0);
        }
        LongBuffer longBuf = tensor.getLongBuffer();
        if (longBuf != null && longBuf.remaining() > 0) {
            return Math.toIntExact(longBuf.get(0));
        }
        throw new InferenceException("Unsupported token_num tensor type: " + tensor.getInfo().type);
    }
}
