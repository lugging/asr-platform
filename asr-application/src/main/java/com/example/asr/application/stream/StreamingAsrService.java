package com.example.asr.application.stream;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.application.metrics.AsrMetricsRecorder;
import com.example.asr.application.port.input.StreamingAsrUseCase;
import com.example.asr.application.port.output.ModelReadinessPort;
import com.example.asr.application.port.output.SpeechRecognizer;
import com.example.asr.application.port.output.StreamPcmChunkizer;
import com.example.asr.application.port.output.StreamPcmChunkizer.DecodedPcmSlice;
import com.example.asr.application.port.output.StreamPcmChunkizer.SessionAudioStream;
import com.example.asr.application.stream.StreamingStatsSnapshot.ConnectionCounts;
import com.example.asr.application.stream.StreamingStatsSnapshot.StatsReport;
import com.example.asr.application.stream.StreamingStatsSnapshot.WorkerSnapshot;
import com.example.asr.core.enums.ModelLifecycleState;
import com.example.asr.core.exception.AsrException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.core.stream.StreamEndpointConfig;
import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamSegment;
import com.example.asr.core.stream.StreamWireErrorCode;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Application-layer streaming ASR coordinator implementing API.md sections 2-10:
 * - Dedicated decode worker threads (`nn_pool_size`) with least-loaded session assignment
 * - Per-session bounded input queue (`max_queue_size`) with lossless backpressure
 * - Outbound mailbox with consecutive `partial` coalescing
 * - Three-rule silence endpoint detection + 0.3s tail silence padding
 * - Structured result, session and optional per-frame debug logging
 */
public final class StreamingAsrService implements StreamingAsrUseCase, AutoCloseable {

    private static final Logger wsLog = LoggerFactory.getLogger("asr.ws");
    private static final Logger resultLog = LoggerFactory.getLogger("asr.result");
    private static final Logger audioLog = LoggerFactory.getLogger("asr.audio");

    private static final byte[] END_SENTINEL = new byte[0];
    private static final int FRAME_WINDOW_MS = 20;

    private final SpeechRecognizer recognizer;
    private final ModelReadinessPort readinessPort;
    private final StreamPcmChunkizer pcmChunkizer;
    private final StreamingStatsRegistry statsRegistry;
    private final StreamEndpointConfig endpointConfig;
    private final int maxQueueSize;
    private final Duration stepInferenceTimeout;
    private final boolean logResults;
    private final boolean logAudioFrames;
    private final boolean logPerConnectionStats;
    private final AsrMetricsRecorder metricsRecorder;

    private final StreamDecodeWorker[] workers;
    private final ExecutorService deliveryExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public StreamingAsrService(
            SpeechRecognizer recognizer,
            ModelReadinessPort readinessPort,
            StreamPcmChunkizer pcmChunkizer,
            StreamingStatsRegistry statsRegistry,
            StreamEndpointConfig endpointConfig,
            int maxQueueSize,
            Duration stepInferenceTimeout,
            boolean logResults,
            boolean logAudioFrames,
            boolean logPerConnectionStats,
            AsrMetricsRecorder metricsRecorder) {
        this.recognizer = Objects.requireNonNull(recognizer, "recognizer must not be null");
        this.readinessPort = Objects.requireNonNull(readinessPort, "readinessPort must not be null");
        this.pcmChunkizer = Objects.requireNonNull(pcmChunkizer, "pcmChunkizer must not be null");
        this.statsRegistry = Objects.requireNonNull(statsRegistry, "statsRegistry must not be null");
        this.endpointConfig = Objects.requireNonNull(endpointConfig, "endpointConfig must not be null");
        if (maxQueueSize < 1) {
            throw new IllegalArgumentException("maxQueueSize must be >= 1");
        }
        this.maxQueueSize = maxQueueSize;
        this.stepInferenceTimeout = Objects.requireNonNull(stepInferenceTimeout, "stepInferenceTimeout must not be null");
        this.logResults = logResults;
        this.logAudioFrames = logAudioFrames;
        this.logPerConnectionStats = logPerConnectionStats;
        this.metricsRecorder = metricsRecorder == null ? AsrMetricsRecorder.noop() : metricsRecorder;

        AtomicInteger deliveryIdx = new AtomicInteger(1);
        this.deliveryExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "asr-ws-outbound-" + deliveryIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        int count = statsRegistry.workerCount();
        this.workers = new StreamDecodeWorker[count];
        for (int i = 0; i < count; i++) {
            this.workers[i] = new StreamDecodeWorker(i);
            this.workers[i].start();
        }
    }

    @Override
    public boolean isModelReady() {
        return !closed.get() && readinessPort.isReady();
    }

    @Override
    public ModelLifecycleState lifecycleState() {
        return readinessPort.currentState();
    }

    @Override
    public String failureReason() {
        return readinessPort.failureReason();
    }

    @Override
    public ModelDescriptor modelDescriptor() {
        return recognizer.descriptor();
    }

    @Override
    public boolean isPunctuationEnabled() {
        return endpointConfig.punctuationEnabled();
    }

    @Override
    public int workerCount() {
        return statsRegistry.workerCount();
    }

    @Override
    public int maxConnections() {
        return statsRegistry.maxConnections();
    }

    @Override
    public double uptimeSeconds() {
        return statsRegistry.uptimeSeconds();
    }

    @Override
    public ConnectionCounts connectionCounts() {
        return statsRegistry.connectionCounts();
    }

    @Override
    public List<WorkerSnapshot> workerSnapshots() {
        if (!readinessPort.isReady()) {
            return List.of();
        }
        return statsRegistry.workerSnapshots();
    }

    @Override
    public StatsReport statsReport() {
        return statsRegistry.snapshot();
    }

    @Override
    public void recordUnauthorizedConnection() {
        statsRegistry.recordUnauthorized();
    }

    @Override
    public void recordProtocolError() {
        statsRegistry.recordProtocolError();
    }

    @Override
    public void recordDecodeError() {
        statsRegistry.recordDecodeError();
    }

    @Override
    public void recordMessageSent() {
        statsRegistry.recordMessageSent();
    }

    @Override
    public boolean tryAcquireConnectionSlot() {
        return statsRegistry.tryAcquireConnection();
    }

    @Override
    public void releaseConnectionSlot() {
        statsRegistry.releaseConnection();
    }

    @Override
    public void validateAudioFrameOnArrival(byte[] data, StreamSampleFormat format) {
        pcmChunkizer.validateFrameOnArrival(data, format);
    }

    @Override
    public StreamingSessionHandle openSession(
            String sessionId,
            int initialSampleRate,
            StreamSampleFormat initialFormat,
            StreamingSessionHandle.Listener listener) {
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        Objects.requireNonNull(initialFormat, "initialFormat must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        if (!isModelReady()) {
            throw new StreamProtocolException(
                    StreamWireErrorCode.SERVER_BUSY,
                    "the model is still loading, retry later");
        }
        int workerIdx = statsRegistry.acquireLeastLoadedWorker();
        StreamDecodeWorker worker = workers[workerIdx];
        LiveSession session = new LiveSession(sessionId, initialSampleRate, initialFormat, worker, listener);
        worker.attach(session);
        wsLog.info(
                "session {} opened (sample_rate={}, sample_format={}, worker=asr-stream-worker-{})",
                sessionId,
                initialSampleRate,
                initialFormat.wireName(),
                workerIdx);
        return session;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (StreamDecodeWorker worker : workers) {
            worker.shutdown();
        }
        deliveryExecutor.shutdownNow();
    }

    private final class StreamDecodeWorker {
        private final int index;
        private final CopyOnWriteArrayList<LiveSession> sessions = new CopyOnWriteArrayList<>();
        private final BlockingQueue<Boolean> wakeSignal = new LinkedBlockingQueue<>(1);
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final Thread thread;

        private StreamDecodeWorker(int index) {
            this.index = index;
            this.thread = new Thread(this::runLoop, "asr-stream-worker-" + index);
            this.thread.setDaemon(true);
        }

        void start() {
            thread.start();
        }

        void attach(LiveSession session) {
            sessions.add(session);
            wake();
        }

        void detach(LiveSession session) {
            if (sessions.remove(session)) {
                statsRegistry.releaseWorker(index);
            }
        }

        void wake() {
            wakeSignal.offer(Boolean.TRUE);
        }

        void shutdown() {
            running.set(false);
            for (LiveSession session : sessions) {
                session.close();
            }
            thread.interrupt();
            try {
                thread.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void runLoop() {
            while (running.get()) {
                try {
                    wakeSignal.poll(50L, TimeUnit.MILLISECONDS);
                    boolean moreWork;
                    do {
                        moreWork = false;
                        for (LiveSession session : sessions) {
                            if (session.isClosedOrAborted()) {
                                detach(session);
                                continue;
                            }
                            if (session.processAvailableOnWorker()) {
                                moreWork = true;
                            }
                            if (session.isFinishedOrAborted()) {
                                detach(session);
                            }
                        }
                    } while (moreWork && running.get());
                } catch (InterruptedException e) {
                    if (!running.get()) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } catch (Throwable t) {
                    wsLog.error("Unexpected error in stream worker {}", index, t);
                }
            }
        }
    }

    private final class LiveSession implements StreamingSessionHandle {

        private final String sessionId;
        private final StreamDecodeWorker worker;
        private final Listener listener;
        private final BlockingQueue<byte[]> inQueue;
        private final long createdAtNanos = System.nanoTime();

        private volatile int sampleRate;
        private volatile StreamSampleFormat sampleFormat;
        private final AtomicBoolean audioStarted = new AtomicBoolean(false);
        private final AtomicBoolean closedFlag = new AtomicBoolean(false);
        private final AtomicBoolean abortedFlag = new AtomicBoolean(false);
        private final AtomicBoolean finishedFlag = new AtomicBoolean(false);

        private final AtomicLong framesIn = new AtomicLong(0L);
        private final AtomicLong receivedBytes = new AtomicLong(0L);
        private volatile int segmentIndex = 0;

        // Outbound coalescing mailbox
        private final Object mailboxLock = new Object();
        private final ArrayDeque<OutboundItem> mailbox = new ArrayDeque<>();
        private boolean deliveryScheduled = false;
        private int messagesDelivered = 0;

        // Worker-confined acoustic state
        private SessionAudioStream audioStream;
        private int targetSampleRate;
        private float[] pendingWindow = new float[0];
        private float[] segmentBuffer = new float[16000 * 4];
        private int segmentSamples = 0;
        private int trailingSilenceSamples = 0;
        private int preSpeechSilenceSamples = 0;
        private boolean hasSpeechInSegment = false;
        private int samplesSinceLastPartial = 0;
        private String lastPartialText = "";
        private final List<StreamSegment> finalizedSegments = new ArrayList<>();
        private long totalSourceSamples = 0L;
        private double totalDecodeSeconds = 0.0d;
        private double lastStepDecodeSeconds = 0.0d;

        private LiveSession(
                String sessionId,
                int initialSampleRate,
                StreamSampleFormat initialFormat,
                StreamDecodeWorker worker,
                Listener listener) {
            this.sessionId = sessionId;
            this.sampleRate = initialSampleRate;
            this.sampleFormat = initialFormat;
            this.worker = worker;
            this.listener = listener;
            this.inQueue = new ArrayBlockingQueue<>(maxQueueSize);
        }

        @Override
        public String sessionId() {
            return sessionId;
        }

        @Override
        public int sampleRate() {
            return sampleRate;
        }

        @Override
        public StreamSampleFormat sampleFormat() {
            return sampleFormat;
        }

        @Override
        public int currentSegment() {
            return segmentIndex;
        }

        @Override
        public long framesReceived() {
            return framesIn.get();
        }

        @Override
        public double receivedAudioSeconds() {
            int rate = sampleRate;
            int width = sampleFormat.bytesPerSample();
            if (rate <= 0 || width <= 0) {
                return 0.0d;
            }
            return (double) receivedBytes.get() / ((double) rate * width);
        }

        @Override
        public synchronized void reconfigureBeforeAudio(int newSampleRate, StreamSampleFormat newFormat) {
            if (audioStarted.get()) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_MESSAGE,
                        "config frames are only allowed before the first audio chunk; send 'Done' to finish");
            }
            if (newSampleRate < 8000 || newSampleRate > 384000) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_CONFIG,
                        "sample_rate must be an integer between 8000 and 384000");
            }
            this.sampleRate = newSampleRate;
            this.sampleFormat = Objects.requireNonNull(newFormat, "newFormat must not be null");
        }

        @Override
        public void submitAudio(byte[] pcmBytes) {
            if (pcmBytes == null || pcmBytes.length == 0 || isClosedOrAborted()) {
                return;
            }
            audioStarted.set(true);
            long frameNo = framesIn.incrementAndGet();
            long totalBytes = receivedBytes.addAndGet(pcmBytes.length);
            if (logAudioFrames) {
                double recvSec = (double) totalBytes / ((double) sampleRate * sampleFormat.bytesPerSample());
                audioLog.debug(
                        "session={} frame={} bytes={} received={}s",
                        sessionId,
                        frameNo,
                        pcmBytes.length,
                        String.format("%.2f", recvSec));
            }
            enqueueBlocking(Arrays.copyOf(pcmBytes, pcmBytes.length));
        }

        @Override
        public void submitEnd() {
            audioStarted.set(true);
            wsLog.info(
                    "session {}: received 'Done', {} frame(s), {}s audio",
                    sessionId,
                    framesIn.get(),
                    String.format("%.2f", receivedAudioSeconds()));
            enqueueBlocking(END_SENTINEL);
        }

        private void enqueueBlocking(byte[] item) {
            while (!isClosedOrAborted()) {
                try {
                    if (inQueue.offer(item, 200L, TimeUnit.MILLISECONDS)) {
                        worker.wake();
                        return;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        @Override
        public void close() {
            if (!closedFlag.compareAndSet(false, true)) {
                return;
            }
            abortedFlag.set(true);
            inQueue.clear();
            synchronized (mailboxLock) {
                mailbox.clear();
            }
            worker.detach(this);
            if (logPerConnectionStats) {
                double wallSec = (System.nanoTime() - createdAtNanos) / 1_000_000_000.0d;
                double audioSec = audioSeconds();
                double rtf = audioSec > 0.0d ? (totalDecodeSeconds / audioSec) : 0.0d;
                wsLog.info(
                        "session {} closed: sample_rate={}, frames_in={}, audio_seconds={}, wall_seconds={}, decode_seconds={}, rtf={}, segments={}, messages_sent={}",
                        sessionId,
                        sampleRate,
                        framesIn.get(),
                        String.format("%.2f", audioSec),
                        String.format("%.2f", wallSec),
                        String.format("%.3f", totalDecodeSeconds),
                        String.format("%.3f", rtf),
                        finalizedSegments.size(),
                        messagesDelivered);
            }
        }

        boolean isClosedOrAborted() {
            return closedFlag.get() || abortedFlag.get();
        }

        boolean isFinishedOrAborted() {
            return finishedFlag.get() || isClosedOrAborted();
        }

        private double audioSeconds() {
            int rate = sampleRate;
            return rate > 0 ? ((double) totalSourceSamples / rate) : 0.0d;
        }

        boolean processAvailableOnWorker() {
            if (isClosedOrAborted() || finishedFlag.get()) {
                return false;
            }
            byte[] item = inQueue.poll();
            if (item == null) {
                return false;
            }

            try {
                ensureAudioStreamInitialized();
                boolean sawEnd = false;
                while (item != null) {
                    if (item == END_SENTINEL) {
                        sawEnd = true;
                        break;
                    }
                    DecodedPcmSlice slice = audioStream.feed(item);
                    totalSourceSamples += slice.sourceSampleCount();
                    if (slice.targetRateSamples().length > 0) {
                        processTargetSamples(slice.targetRateSamples(), false);
                    }
                    if (isClosedOrAborted()) {
                        return false;
                    }
                    item = inQueue.poll();
                }

                if (sawEnd) {
                    float[] flushed = audioStream.finishAndFlush();
                    if (flushed.length > 0) {
                        processTargetSamples(flushed, true);
                    } else if (pendingWindow.length > 0) {
                        processTargetSamples(new float[0], true);
                    }
                    finalizeStreamOnWorker();
                    finishedFlag.set(true);
                    return false;
                }

                // Emit intermediate partial when queue has caught up and enough new speech arrived
                maybeEmitPartialOnWorker();
                return !inQueue.isEmpty();
            } catch (StreamProtocolException spe) {
                handleWorkerFailure(spe.wireErrorCode(), spe.getMessage(), spe);
                return false;
            } catch (Throwable ex) {
                wsLog.error("session {}: decoding failed", sessionId, ex);
                handleWorkerFailure(StreamWireErrorCode.DECODE_ERROR, "audio decoding failed", ex);
                return false;
            }
        }

        private void ensureAudioStreamInitialized() {
            if (audioStream == null) {
                this.targetSampleRate = Math.max(8000, recognizer.descriptor().sampleRate());
                this.audioStream = pcmChunkizer.openStream(sampleRate, targetSampleRate, sampleFormat);
            }
        }

        private void processTargetSamples(float[] samples, boolean flushRemainder) {
            int windowSize = Math.max(160, (targetSampleRate * FRAME_WINDOW_MS) / 1000);
            float[] combined;
            if (pendingWindow.length == 0) {
                combined = samples;
            } else if (samples.length == 0) {
                combined = pendingWindow;
            } else {
                combined = new float[pendingWindow.length + samples.length];
                System.arraycopy(pendingWindow, 0, combined, 0, pendingWindow.length);
                System.arraycopy(samples, 0, combined, pendingWindow.length, samples.length);
            }

            int offset = 0;
            while (offset + windowSize <= combined.length) {
                processWindowFrame(combined, offset, windowSize);
                offset += windowSize;
            }

            if (flushRemainder && offset < combined.length) {
                processWindowFrame(combined, offset, combined.length - offset);
                pendingWindow = new float[0];
            } else if (offset < combined.length) {
                pendingWindow = Arrays.copyOfRange(combined, offset, combined.length);
            } else {
                pendingWindow = new float[0];
            }
        }

        private void processWindowFrame(float[] array, int offset, int length) {
            double sumSq = 0.0d;
            for (int i = 0; i < length; i++) {
                float v = array[offset + i];
                sumSq += (double) v * v;
            }
            double rms = Math.sqrt(sumSq / length);
            boolean silentFrame = rms < endpointConfig.silenceRmsThreshold();

            if (!hasSpeechInSegment && silentFrame) {
                // Keep at most 100ms pre-roll silence before speech begins, while still tracking rule1
                int maxPreRoll = targetSampleRate / 10;
                if (segmentSamples < maxPreRoll) {
                    int toCopy = Math.min(length, maxPreRoll - segmentSamples);
                    appendSegmentSamples(array, offset, toCopy);
                }
                preSpeechSilenceSamples += length;
                trailingSilenceSamples += length;
            } else {
                if (silentFrame) {
                    trailingSilenceSamples += length;
                } else {
                    hasSpeechInSegment = true;
                    trailingSilenceSamples = 0;
                }
                appendSegmentSamples(array, offset, length);
                samplesSinceLastPartial += length;
            }

            double trailingSilenceSec = (double) trailingSilenceSamples / targetSampleRate;
            double totalUtteranceSec = (double) (segmentSamples + preSpeechSilenceSamples) / targetSampleRate;

            boolean rule1 = trailingSilenceSec >= endpointConfig.rule1MinTrailingSilenceSeconds();
            boolean rule2 = hasSpeechInSegment && trailingSilenceSec >= endpointConfig.rule2MinTrailingSilenceSeconds();
            boolean rule3 = hasSpeechInSegment && totalUtteranceSec >= endpointConfig.rule3MinUtteranceLengthSeconds();

            if (rule1 || rule2 || rule3) {
                cutEndpointSegmentOnWorker();
            }
        }

        private void appendSegmentSamples(float[] src, int offset, int length) {
            if (length <= 0) {
                return;
            }
            if (segmentSamples + length > segmentBuffer.length) {
                int newCap = Math.max(segmentBuffer.length * 2, segmentSamples + length + targetSampleRate);
                segmentBuffer = Arrays.copyOf(segmentBuffer, newCap);
            }
            System.arraycopy(src, offset, segmentBuffer, segmentSamples, length);
            segmentSamples += length;
        }

        private void cutEndpointSegmentOnWorker() {
            if (!hasSpeechInSegment || segmentSamples == 0) {
                resetActiveSegment();
                return;
            }
            String recognized = runInferenceWithTailPadding(segmentBuffer, segmentSamples);
            resetActiveSegment();
            if (recognized.isEmpty()) {
                return;
            }
            String formatted = applyPunctuationIfEnabled(recognized);
            int seg = segmentIndex;
            finalizedSegments.add(new StreamSegment(seg, formatted));
            enqueueOutbound(OutboundItem.event(StreamEvent.finalSegment(seg, formatted)));
            logRecognitionResult("final", seg, formatted, "");
            segmentIndex = seg + 1;
        }

        private void maybeEmitPartialOnWorker() {
            if (!hasSpeechInSegment || segmentSamples == 0) {
                return;
            }
            int partialIntervalSamples = Math.max(
                    targetSampleRate / 10,
                    (int) Math.round(endpointConfig.partialIntervalSeconds() * targetSampleRate));
            if (samplesSinceLastPartial < partialIntervalSamples) {
                return;
            }
            samplesSinceLastPartial = 0;
            String text = runInferenceWithTailPadding(segmentBuffer, segmentSamples);
            if (!text.isEmpty() && !text.equals(lastPartialText)) {
                lastPartialText = text;
                int seg = segmentIndex;
                enqueueOutbound(OutboundItem.event(StreamEvent.partial(seg, text)));
                logRecognitionResult("partial", seg, text, "");
            }
        }

        private void finalizeStreamOnWorker() {
            String finalText = "";
            if (hasSpeechInSegment && segmentSamples > 0) {
                String raw = runInferenceWithTailPadding(segmentBuffer, segmentSamples);
                if (!raw.isEmpty()) {
                    finalText = applyPunctuationIfEnabled(raw);
                    int seg = segmentIndex;
                    finalizedSegments.add(new StreamSegment(seg, finalText));
                    enqueueOutbound(OutboundItem.event(StreamEvent.finalSegment(seg, finalText)));
                    logRecognitionResult("final", seg, finalText, "");
                }
            }
            resetActiveSegment();

            int finalSeg = segmentIndex;
            StreamEvent complete = StreamEvent.complete(
                    finalSeg,
                    finalText,
                    sessionId,
                    audioSeconds(),
                    finalizedSegments);
            logRecognitionResult("complete", finalSeg, finalText, " segments=" + finalizedSegments.size());
            enqueueOutbound(OutboundItem.event(complete));
            enqueueOutbound(OutboundItem.completed());
        }

        private String runInferenceWithTailPadding(float[] pcm, int validLength) {
            int padSamples = (int) Math.round(endpointConfig.tailPaddingSeconds() * targetSampleRate);
            float[] padded = new float[validLength + Math.max(0, padSamples)];
            System.arraycopy(pcm, 0, padded, 0, validLength);

            AudioData audioData = new AudioData(padded, targetSampleRate, 1);
            RecognitionContext ctx = new RecognitionContext("ws-" + sessionId, stepInferenceTimeout);
            long startNanos = System.nanoTime();
            RecognitionResult res = recognizer.recognize(audioData, RecognitionOptions.defaults(), ctx);
            double decodeSec = (System.nanoTime() - startNanos) / 1_000_000_000.0d;
            double stepAudioSec = (double) validLength / targetSampleRate;

            lastStepDecodeSeconds = decodeSec;
            totalDecodeSeconds += decodeSec;
            statsRegistry.recordDecodeStep(worker.index, stepAudioSec, decodeSec);
            metricsRecorder.recordSuccess(res);

            return res.text() == null ? "" : res.text().trim();
        }

        private void resetActiveSegment() {
            segmentSamples = 0;
            trailingSilenceSamples = 0;
            preSpeechSilenceSamples = 0;
            hasSpeechInSegment = false;
            samplesSinceLastPartial = 0;
            lastPartialText = "";
        }

        private String applyPunctuationIfEnabled(String text) {
            if (!endpointConfig.punctuationEnabled() || text == null || text.isBlank()) {
                return text;
            }
            String trimmed = text.trim();
            char last = trimmed.charAt(trimmed.length() - 1);
            if ("。！？.!?,，；;".indexOf(last) >= 0) {
                return trimmed;
            }
            return trimmed + "。";
        }

        private void logRecognitionResult(String kind, int seg, String text, String extra) {
            if (!logResults) {
                return;
            }
            double audioSec = audioSeconds();
            double rtf = audioSec > 0.0d ? (totalDecodeSeconds / audioSec) : 0.0d;
            resultLog.info(
                    "session={} seg={} kind={} audio={}s decode={}s step={}s rtf={} text={}{}",
                    sessionId,
                    seg,
                    kind,
                    String.format("%.2f", audioSec),
                    String.format("%.3f", totalDecodeSeconds),
                    String.format("%.3f", lastStepDecodeSeconds),
                    String.format("%.3f", rtf),
                    text,
                    extra);
        }

        private void handleWorkerFailure(StreamWireErrorCode code, String message, Throwable cause) {
            if (!abortedFlag.compareAndSet(false, true)) {
                return;
            }
            inQueue.clear();
            if (code.isProtocolError()) {
                statsRegistry.recordProtocolError();
            } else {
                statsRegistry.recordDecodeError();
            }
            if (cause instanceof AsrException asrEx) {
                metricsRecorder.recordFailure(asrEx.errorCode(), 0L);
            }
            enqueueOutbound(OutboundItem.failed(code.wireCode(), code.closeCode(), message));
        }

        private void enqueueOutbound(OutboundItem item) {
            if (closedFlag.get()) {
                return;
            }
            synchronized (mailboxLock) {
                if (item.kind == OutboundKind.EVENT && StreamEvent.TYPE_PARTIAL.equals(item.event.type())) {
                    OutboundItem tail = mailbox.peekLast();
                    if (tail != null
                            && tail.kind == OutboundKind.EVENT
                            && StreamEvent.TYPE_PARTIAL.equals(tail.event.type())
                            && tail.event.segment() == item.event.segment()) {
                        mailbox.pollLast();
                    }
                }
                mailbox.addLast(item);
                if (deliveryScheduled) {
                    return;
                }
                deliveryScheduled = true;
            }
            deliveryExecutor.execute(this::drainMailbox);
        }

        private void drainMailbox() {
            while (true) {
                OutboundItem next;
                synchronized (mailboxLock) {
                    next = mailbox.pollFirst();
                    if (next == null) {
                        deliveryScheduled = false;
                        return;
                    }
                }
                if (closedFlag.get()) {
                    synchronized (mailboxLock) {
                        mailbox.clear();
                        deliveryScheduled = false;
                    }
                    return;
                }
                try {
                    switch (next.kind) {
                        case EVENT -> {
                            messagesDelivered++;
                            listener.onEvent(next.event);
                        }
                        case COMPLETED -> {
                            listener.onStreamCompleted();
                            return;
                        }
                        case FAILED -> {
                            listener.onStreamFailed(next.wireCode, next.closeCode, next.errorMessage);
                            return;
                        }
                    }
                } catch (RuntimeException ex) {
                    wsLog.debug("session {}: outbound delivery aborted ({})", sessionId, ex.getMessage());
                    close();
                    return;
                }
            }
        }
    }

    private enum OutboundKind {
        EVENT,
        COMPLETED,
        FAILED
    }

    private record OutboundItem(
            OutboundKind kind,
            StreamEvent event,
            String wireCode,
            int closeCode,
            String errorMessage
    ) {
        static OutboundItem event(StreamEvent e) {
            return new OutboundItem(OutboundKind.EVENT, e, null, 0, null);
        }

        static OutboundItem completed() {
            return new OutboundItem(OutboundKind.COMPLETED, null, null, 1000, null);
        }

        static OutboundItem failed(String wireCode, int closeCode, String errorMessage) {
            return new OutboundItem(OutboundKind.FAILED, null, wireCode, closeCode, errorMessage);
        }
    }
}
