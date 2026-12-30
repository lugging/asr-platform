package com.example.asr.paraformer.runtime;

import ai.onnxruntime.OnnxModelMetadata;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.example.asr.core.exception.InferenceException;
import com.example.asr.core.exception.ModelLoadException;
import com.example.asr.core.exception.ModelNotReadyException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the native OrtSession and OrtSession.SessionOptions for a model version.
 * Enforces two critical native invariants:
 * 1. In-flight `session.run()` calls hold a shared read lock; `close()` acquires the write lock
 *    so native memory is never freed while a worker thread is executing inside JNI.
 * 2. `OrtSession` is always closed BEFORE `OrtSession.SessionOptions` per ONNX Runtime Java spec.
 */
public final class OnnxModelRuntime implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OnnxModelRuntime.class);

    public interface SessionLease extends AutoCloseable {
        OrtSession session();

        @Override
        void close();
    }

    private final OrtEnvironment environment;
    private final OrtSession.SessionOptions options;
    private final OrtSession session;
    private final OnnxModelMetadata metadata;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public OnnxModelRuntime(OrtEnvironment environment, Path modelPath, OnnxRuntimeConfig config) {
        this.environment = Objects.requireNonNull(environment, "environment must not be null");
        Objects.requireNonNull(modelPath, "modelPath must not be null");
        Objects.requireNonNull(config, "config must not be null");

        OrtSession.SessionOptions createdOptions = null;
        OrtSession createdSession = null;
        try {
            createdOptions = new OrtSession.SessionOptions();
            createdOptions.setIntraOpNumThreads(Math.max(1, config.intraOpThreads()));
            if (config.parallelExecution()) {
                createdOptions.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.PARALLEL);
                createdOptions.setInterOpNumThreads(Math.max(1, config.interOpThreads()));
            } else {
                createdOptions.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            }
            createdOptions.setOptimizationLevel(parseOptLevel(config.optimizationLevel()));
            configureProvider(createdOptions, config.provider());

            createdSession = environment.createSession(modelPath.toString(), createdOptions);
            this.options = createdOptions;
            this.session = createdSession;
            this.metadata = createdSession.getMetadata();
        } catch (OrtException | RuntimeException ex) {
            if (createdSession != null) {
                try {
                    createdSession.close();
                } catch (OrtException suppressed) {
                    ex.addSuppressed(suppressed);
                }
            }
            if (createdOptions != null) {
                createdOptions.close();
            }
            throw new ModelLoadException("Failed to initialize ONNX Runtime session for " + modelPath.getFileName(), ex);
        }
    }

    public OrtEnvironment environment() {
        return environment;
    }

    public OnnxModelMetadata metadata() {
        return metadata;
    }

    /**
     * Used during startup inspection before external traffic is admitted.
     */
    public OrtSession rawSessionForInspection() {
        if (closed.get()) {
            throw new ModelNotReadyException("ONNX runtime session is already closed");
        }
        return session;
    }

    public SessionLease acquireSessionLease() {
        rwLock.readLock().lock();
        if (closed.get()) {
            rwLock.readLock().unlock();
            throw new ModelNotReadyException("ONNX runtime session is closed and cannot accept inference");
        }
        return new SessionLease() {
            private final AtomicBoolean released = new AtomicBoolean(false);

            @Override
            public OrtSession session() {
                return session;
            }

            @Override
            public void close() {
                if (released.compareAndSet(false, true)) {
                    rwLock.readLock().unlock();
                }
            }
        };
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        rwLock.writeLock().lock();
        try {
            try {
                session.close();
            } catch (OrtException ex) {
                log.warn("Error closing OrtSession: {}", ex.getMessage());
                throw new InferenceException("Failed to close OrtSession cleanly", ex);
            } finally {
                options.close();
            }
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private static OrtSession.SessionOptions.OptLevel parseOptLevel(String level) {
        if (level == null || level.isBlank()) {
            return OrtSession.SessionOptions.OptLevel.ALL_OPT;
        }
        return switch (level.trim().toUpperCase()) {
            case "NO_OPT" -> OrtSession.SessionOptions.OptLevel.NO_OPT;
            case "BASIC_OPT" -> OrtSession.SessionOptions.OptLevel.BASIC_OPT;
            case "EXTENDED_OPT" -> OrtSession.SessionOptions.OptLevel.EXTENDED_OPT;
            default -> OrtSession.SessionOptions.OptLevel.ALL_OPT;
        };
    }

    private static void configureProvider(OrtSession.SessionOptions opts, String provider) throws OrtException {
        if (provider == null || provider.isBlank() || "CPU".equalsIgnoreCase(provider.trim())) {
            return; // Default CPUExecutionProvider is always registered
        }
        String normalized = provider.trim().toUpperCase();
        if ("CUDA".equals(normalized)) {
            opts.addCUDA(0);
        } else if ("COREML".equals(normalized)) {
            opts.addCoreML();
        } else {
            throw new ModelLoadException("Unsupported ONNX ExecutionProvider: " + provider);
        }
    }
}
