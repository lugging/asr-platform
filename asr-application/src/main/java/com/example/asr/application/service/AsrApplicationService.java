package com.example.asr.application.service;

import com.example.asr.application.command.RecognizeCommand;
import com.example.asr.application.metrics.AsrMetricsRecorder;
import com.example.asr.application.port.input.RecognizeUseCase;
import com.example.asr.application.port.output.AudioDecoder;
import com.example.asr.application.port.output.ModelReadinessPort;
import com.example.asr.application.port.output.SpeechRecognizer;
import com.example.asr.application.scheduler.RecognitionScheduler;
import com.example.asr.core.enums.ModelCapability;
import com.example.asr.core.error.AsrErrorCode;
import com.example.asr.core.exception.AsrException;
import com.example.asr.core.exception.InvalidAudioException;
import com.example.asr.core.exception.InvalidRequestException;
import com.example.asr.core.exception.ModelNotReadyException;
import com.example.asr.core.exception.UnsupportedCapabilityException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.AudioSpec;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.core.model.StageTimings;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AsrApplicationService implements RecognizeUseCase {

    private static final Logger log = LoggerFactory.getLogger(AsrApplicationService.class);

    private final AudioDecoder audioDecoder;
    private final SpeechRecognizer recognizer;
    private final RecognitionScheduler scheduler;
    private final ModelReadinessPort readinessPort;
    private final AudioSpec audioSpec;
    private final AsrMetricsRecorder metrics;

    public AsrApplicationService(
            AudioDecoder audioDecoder,
            SpeechRecognizer recognizer,
            RecognitionScheduler scheduler,
            ModelReadinessPort readinessPort,
            AudioSpec audioSpec,
            AsrMetricsRecorder metrics) {
        this.audioDecoder = Objects.requireNonNull(audioDecoder, "audioDecoder must not be null");
        this.recognizer = Objects.requireNonNull(recognizer, "recognizer must not be null");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
        this.readinessPort = Objects.requireNonNull(readinessPort, "readinessPort must not be null");
        this.audioSpec = Objects.requireNonNull(audioSpec, "audioSpec must not be null");
        this.metrics = metrics == null ? AsrMetricsRecorder.noop() : metrics;
    }

    @Override
    public CompletionStage<RecognitionResult> recognize(RecognizeCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        long requestStartNanos = System.nanoTime();

        try {
            ensureReadyAndSupported(command);
        } catch (AsrException ex) {
            metrics.recordFailure(ex.errorCode(), 0L);
            return CompletableFuture.failedFuture(ex);
        }

        return scheduler.submit(command.context(), queueWaitMs -> {
            command.context().checkDeadline();

            long decodeStart = System.nanoTime();
            AudioData audio;
            try (InputStream stream = command.audio().openStream()) {
                audio = audioDecoder.decode(
                        stream,
                        command.audio().filename(),
                        command.audio().contentType(),
                        audioSpec);
            } catch (IOException ex) {
                throw new InvalidAudioException("Failed to read uploaded audio stream", ex);
            }
            long decodeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - decodeStart);

            command.context().checkDeadline();

            RecognitionResult rawResult = recognizer.recognize(audio, command.options(), command.context());
            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartNanos);
            StageTimings fullTimings = rawResult.timings().withOrchestration(queueWaitMs, decodeMs, totalMs);
            RecognitionResult enriched = rawResult.withTimings(totalMs, fullTimings);

            metrics.recordSuccess(enriched);
            log.info(
                    "asr_completed requestId={} model={} version={} audioDurationMs={} queueTimeMs={} decodeTimeMs={} featureTimeMs={} inferenceTimeMs={} postProcessTimeMs={} totalTimeMs={} rtf={} status=SUCCESS",
                    command.context().requestId(),
                    enriched.modelName(),
                    enriched.modelVersion(),
                    enriched.audioDurationMs(),
                    fullTimings.queueWaitMs(),
                    fullTimings.audioDecodeMs(),
                    fullTimings.featureExtractMs(),
                    fullTimings.onnxInferenceMs(),
                    fullTimings.postProcessMs(),
                    fullTimings.totalMs(),
                    String.format("%.4f", enriched.rtf()));
            return enriched;
        }).whenComplete((ignored, throwable) -> {
            if (throwable != null) {
                Throwable unwrapped = unwrap(throwable);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStartNanos);
                AsrErrorCode code = (unwrapped instanceof AsrException asrEx)
                        ? asrEx.errorCode()
                        : AsrErrorCode.INTERNAL_ERROR;
                metrics.recordFailure(code, elapsedMs);
                log.warn(
                        "asr_failed requestId={} errorCode={} totalTimeMs={} reason={}",
                        command.context().requestId(),
                        code.code(),
                        elapsedMs,
                        unwrapped.getMessage());
            }
        });
    }

    private void ensureReadyAndSupported(RecognizeCommand command) {
        if (!readinessPort.isReady()) {
            throw new ModelNotReadyException(
                    "ASR model is in state " + readinessPort.currentState() + " and not ready for traffic");
        }
        if (command.audio().sizeBytes() <= 0L) {
            throw new InvalidRequestException("Uploaded audio payload must not be empty");
        }
        ModelDescriptor descriptor = recognizer.descriptor();
        RecognitionOptions options = command.options();

        if (options.enableTimestamp() && !descriptor.supportsCapability(ModelCapability.TIMESTAMP)) {
            throw new UnsupportedCapabilityException(
                    "Model " + descriptor.name() + ":" + descriptor.version() + " does not support timestamps");
        }
        if (options.enablePunctuation() && !descriptor.supportsCapability(ModelCapability.PUNCTUATION)) {
            throw new UnsupportedCapabilityException(
                    "Model " + descriptor.name() + ":" + descriptor.version() + " does not support punctuation");
        }
        String requestedLang = options.normalizedLanguage();
        if (requestedLang != null && !descriptor.supportsLanguage(requestedLang)) {
            throw new UnsupportedCapabilityException(
                    "Model " + descriptor.name() + ":" + descriptor.version()
                            + " does not support language: " + requestedLang);
        }
    }

    private static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException && throwable.getCause() != null) {
            return throwable.getCause();
        }
        return throwable;
    }
}
