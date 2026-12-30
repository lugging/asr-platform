package com.example.asr.paraformer.engine;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.application.port.output.SpeechRecognizer;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.core.model.StageTimings;
import com.example.asr.paraformer.decoder.ParaformerTokenDecoder;
import com.example.asr.paraformer.decoder.TokenPrediction;
import com.example.asr.paraformer.frontend.FeatureBatch;
import com.example.asr.paraformer.frontend.ParaformerFrontend;
import com.example.asr.paraformer.runtime.OnnxModelExecutor;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Pure speech recognition engine coordinating acoustic frontend, ONNX execution and token decoding.
 * Free of Spring annotations, HTTP concerns, thread pools or session lifecycle ownership.
 */
public final class ParaformerRecognizer implements SpeechRecognizer {

    private final ParaformerFrontend frontend;
    private final OnnxModelExecutor executor;
    private final ParaformerTokenDecoder decoder;
    private final ModelDescriptor descriptor;

    public ParaformerRecognizer(
            ParaformerFrontend frontend,
            OnnxModelExecutor executor,
            ParaformerTokenDecoder decoder,
            ModelDescriptor descriptor) {
        this.frontend = Objects.requireNonNull(frontend, "frontend must not be null");
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.decoder = Objects.requireNonNull(decoder, "decoder must not be null");
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor must not be null");
    }

    @Override
    public RecognitionResult recognize(
            AudioData audio,
            RecognitionOptions options,
            RecognitionContext context) {
        Objects.requireNonNull(audio, "audio must not be null");
        Objects.requireNonNull(context, "context must not be null");

        long startNanos = System.nanoTime();
        long audioDurationMs = audio.durationMillis();
        if (audio.isEmpty()) {
            return new RecognitionResult(
                    "",
                    descriptor.name(),
                    descriptor.version(),
                    0L,
                    0L,
                    List.of(),
                    StageTimings.ofInference(0L, 0L, 0L));
        }

        context.checkDeadline();

        long featStart = System.nanoTime();
        FeatureBatch features = frontend.extract(audio);
        long featMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - featStart);

        if (features.isEmpty()) {
            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new RecognitionResult(
                    "",
                    descriptor.name(),
                    descriptor.version(),
                    audioDurationMs,
                    totalMs,
                    List.of(),
                    StageTimings.ofInference(featMs, 0L, 0L));
        }

        context.checkDeadline();

        long inferStart = System.nanoTime();
        TokenPrediction prediction = executor.infer(features, context);
        long inferMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inferStart);

        long decodeStart = System.nanoTime();
        String text = decoder.decode(prediction);
        long postMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - decodeStart);

        long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new RecognitionResult(
                text,
                descriptor.name(),
                descriptor.version(),
                audioDurationMs,
                totalMs,
                List.of(),
                StageTimings.ofInference(featMs, inferMs, postMs));
    }

    @Override
    public ModelDescriptor descriptor() {
        return descriptor;
    }
}
