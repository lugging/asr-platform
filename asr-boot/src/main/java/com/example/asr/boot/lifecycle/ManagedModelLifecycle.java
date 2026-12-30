package com.example.asr.boot.lifecycle;

import ai.onnxruntime.OrtEnvironment;
import com.example.asr.application.context.RecognitionContext;
import com.example.asr.application.port.output.ModelReadinessPort;
import com.example.asr.application.port.output.SpeechRecognizer;
import com.example.asr.application.scheduler.BoundedRecognitionScheduler;
import com.example.asr.boot.properties.AsrProperties;
import com.example.asr.core.enums.ModelLifecycleState;
import com.example.asr.core.exception.ModelLoadException;
import com.example.asr.core.exception.ModelNotReadyException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.paraformer.resource.ParaformerBundleLoader;
import com.example.asr.paraformer.runtime.OnnxRuntimeConfig;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Coordinates the exact startup and graceful shutdown state machine:
 * Startup: NEW -> LOADING -> VALIDATING -> WARMING_UP -> READY (or FAILED)
 * Shutdown: READY -> DRAINING -> drain bounded worker pool -> close OrtSession -> close SessionOptions -> CLOSED
 */
public final class ManagedModelLifecycle implements SmartLifecycle, ModelReadinessPort, SpeechRecognizer {

    private static final Logger log = LoggerFactory.getLogger(ManagedModelLifecycle.class);

    private final AsrProperties properties;
    private final ParaformerBundleLoader bundleLoader;
    private final BoundedRecognitionScheduler scheduler;

    private final AtomicReference<ModelLifecycleState> state = new AtomicReference<>(ModelLifecycleState.NEW);
    private volatile ParaformerBundleLoader.LoadedBundle activeBundle;
    private volatile String failureReason;
    private volatile boolean running;

    public ManagedModelLifecycle(
            AsrProperties properties,
            ParaformerBundleLoader bundleLoader,
            BoundedRecognitionScheduler scheduler) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.bundleLoader = Objects.requireNonNull(bundleLoader, "bundleLoader must not be null");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        state.set(ModelLifecycleState.LOADING);
        failureReason = null;

        try {
            OrtEnvironment environment = OrtEnvironment.getEnvironment();
            OnnxRuntimeConfig ortConfig = new OnnxRuntimeConfig(
                    properties.runtime().provider(),
                    properties.runtime().intraOpThreads(),
                    properties.runtime().interOpThreads(),
                    properties.runtime().isParallelExecution(),
                    properties.runtime().optimizationLevel());

            ParaformerBundleLoader.BundleLoadSpec loadSpec = new ParaformerBundleLoader.BundleLoadSpec(
                    properties.model().name(),
                    properties.model().version(),
                    properties.model().directory(),
                    properties.model().verifyChecksum(),
                    properties.model().warmupEnabled(),
                    ortConfig);

            state.set(ModelLifecycleState.VALIDATING);
            if (properties.model().warmupEnabled()) {
                state.set(ModelLifecycleState.WARMING_UP);
            }
            this.activeBundle = bundleLoader.load(environment, loadSpec);

            int modelSampleRate = activeBundle.recognizer().descriptor().sampleRate();
            if (modelSampleRate != properties.audio().sampleRate()) {
                activeBundle.close();
                activeBundle = null;
                throw new ModelLoadException("Configured asr.audio.sample-rate=" + properties.audio().sampleRate()
                        + " does not match model sampleRate=" + modelSampleRate);
            }

            state.set(ModelLifecycleState.READY);
            running = true;
            log.info("ASR model lifecycle transitioned to READY: {}:{}",
                    properties.model().name(), properties.model().version());
        } catch (RuntimeException ex) {
            state.set(ModelLifecycleState.FAILED);
            failureReason = ex.getMessage();
            log.error("ASR model initialization failed: {}", ex.getMessage(), ex);
            if (properties.model().failFastOnStartup()) {
                throw ex;
            }
            // Keep container alive in FAILED state so Readiness reports DOWN without crash-looping Liveness if configured
            running = true;
        }
    }

    @Override
    public synchronized void stop() {
        if (!running && activeBundle == null) {
            state.set(ModelLifecycleState.CLOSED);
            return;
        }
        log.info("Initiating graceful ASR shutdown: transitioning to DRAINING");
        state.set(ModelLifecycleState.DRAINING);
        scheduler.stopAccepting();

        boolean drained = scheduler.drainAndShutdown(properties.execution().drainTimeout());
        if (!drained) {
            log.warn("Drain timeout elapsed while waiting for in-flight inference; acquiring session write lock before closing");
        }

        ParaformerBundleLoader.LoadedBundle bundle = this.activeBundle;
        this.activeBundle = null;
        if (bundle != null) {
            bundle.close();
        }
        running = false;
        state.set(ModelLifecycleState.CLOSED);
        log.info("ASR model lifecycle transitioned to CLOSED");
    }

    @Override
    public void stop(Runnable callback) {
        try {
            stop();
        } finally {
            callback.run();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Start before web traffic; stop after graceful web server drain
        return Integer.MAX_VALUE - 100;
    }

    @Override
    public ModelLifecycleState currentState() {
        return state.get();
    }

    @Override
    public String failureReason() {
        return failureReason;
    }

    @Override
    public RecognitionResult recognize(
            AudioData audio,
            RecognitionOptions options,
            RecognitionContext context) {
        ParaformerBundleLoader.LoadedBundle bundle = this.activeBundle;
        if (bundle == null || !state.get().isReadyForTraffic()) {
            throw new ModelNotReadyException("ASR model is not in READY state: " + state.get());
        }
        return bundle.recognizer().recognize(audio, options, context);
    }

    @Override
    public ModelDescriptor descriptor() {
        ParaformerBundleLoader.LoadedBundle bundle = this.activeBundle;
        if (bundle != null) {
            return bundle.recognizer().descriptor();
        }
        return new ModelDescriptor(
                properties.model().name(),
                properties.model().version(),
                properties.audio().sampleRate(),
                Set.of(),
                Set.of());
    }
}
