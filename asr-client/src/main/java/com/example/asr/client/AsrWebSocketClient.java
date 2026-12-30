package com.example.asr.client;

import com.example.asr.client.AsrStreamClientConfig.AuthMode;
import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSegment;
import com.example.asr.core.stream.StreamWireErrorCode;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Production-grade JDK 17 WebSocket streaming ASR client implementing API.md:
 * - Bearer header & `?token=` query authentication
 * - Automatic `config` negotiation & `int16`/`float32` chunked binary sending
 * - Periodic empty-text heartbeat (`""`, API.md 3.4) + WebSocket Ping/Pong liveness check
 * - Exponential-backoff automatic reconnection on transient disconnects / 503 / 1013 / 1001,
 *   preserving finalized segments and exactly-once cursor-based replay of unfinalized audio
 * - Immediate fail-fast on non-retryable protocol/auth errors (1003, 1008, 1009)
 */
public final class AsrWebSocketClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AsrWebSocketClient.class);
    private static final int REPLAY_FRAME_CHUNK_BYTES = 32 * 1024;

    private final AsrStreamClientConfig config;
    private final AsrStreamClientListener listener;
    private final AsrStreamClientCodec codec;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;

    private final Object transportLock = new Object();
    private final AtomicBoolean closedByCaller = new AtomicBoolean(false);
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttemptsUsed = new AtomicInteger(0);
    private final AtomicLong connectionGeneration = new AtomicLong(0L);
    private final AtomicLong lastInboundNanos = new AtomicLong(System.nanoTime());

    // Preserved across reconnections with exact byte cursor (`sentReplayOffset`)
    private final List<String> preservedSegmentTexts = new ArrayList<>();
    private final ByteArrayOutputStream pendingUtteranceReplay = new ByteArrayOutputStream(16384);
    private int sentReplayOffset = 0;
    private boolean doneTransmittedOnCurrentSocket = false;

    private volatile boolean doneSentByCaller = false;
    private volatile String latestSessionId = "";
    private volatile double accumulatedPriorDuration = 0.0d;
    private volatile boolean compatDoneObserved = false;
    private volatile StreamEvent terminalErrorEvent;
    private volatile ClientTranscriptResult pendingCompatResult;

    private final CompletableFuture<ClientTranscriptResult> completionFuture = new CompletableFuture<>();
    private volatile WebSocket activeSocket;
    private volatile ScheduledFuture<?> heartbeatFuture;

    public AsrWebSocketClient(AsrStreamClientConfig config, AsrStreamClientListener listener) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.listener = listener == null ? AsrStreamClientListener.noop() : listener;
        this.codec = new AsrStreamClientCodec();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "asr-ws-client-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Establishes the WebSocket connection, retrying with exponential backoff if the server
     * is temporarily returning HTTP 503 (model loading) and `reconnectEnabled` is true.
     */
    public void connect() {
        ensureOpen();
        int attempt = 0;
        while (true) {
            try {
                openSocketOnce(false);
                startHeartbeatLoop();
                return;
            } catch (RuntimeException ex) {
                if (!shouldRetryConnectFailure(ex) || attempt >= config.maxReconnectAttempts()) {
                    throw ex;
                }
                attempt++;
                reconnectAttemptsUsed.incrementAndGet();
                long delayMs = computeBackoffMillis(attempt);
                log.warn("Initial WebSocket connect attempt {} failed ({}), retrying in {}ms",
                        attempt, ex.getMessage(), delayMs);
                listener.onReconnecting(attempt, delayMs, ex);
                sleepInterruptibly(delayMs);
            }
        }
    }

    /**
     * Sends a binary PCM chunk (`int16` or `float32` little-endian) with exact-once cursor tracking
     * across transient disconnects.
     */
    public void sendAudio(byte[] pcmChunk) {
        if (pcmChunk == null || pcmChunk.length == 0) {
            return;
        }
        ensureOpen();
        if (doneSentByCaller) {
            throw new IllegalStateException("Cannot send audio after Done has been sent");
        }
        synchronized (transportLock) {
            appendReplayBufferLocked(pcmChunk);
        }
        flushPendingOutputWithRetry();
    }

    /**
     * Explicitly sends an empty text heartbeat frame (`""`) per API.md section 3.4.
     */
    public void sendHeartbeat() {
        ensureOpen();
        synchronized (transportLock) {
            WebSocket ws = this.activeSocket;
            if (ws != null && !ws.isOutputClosed() && !reconnecting.get() && !doneTransmittedOnCurrentSocket) {
                ws.sendText("", true).exceptionally(ex -> {
                    log.debug("Empty-text heartbeat send failed: {}", ex.getMessage());
                    return null;
                });
            }
        }
    }

    /**
     * Force-drops the underlying transport (useful in fault-injection tests to simulate network drop).
     */
    public void simulateTransportDropForTesting() {
        WebSocket ws;
        long gen = connectionGeneration.get();
        synchronized (transportLock) {
            ws = this.activeSocket;
        }
        if (ws != null) {
            ws.abort();
            triggerReconnectAsync(gen, 1006, new IllegalStateException("Simulated mid-stream transport drop"));
        }
    }

    /**
     * Sends `"Done"` and blocks up to `drainTimeout` for `complete` (and `"Done!"` on compat endpoint).
     */
    public ClientTranscriptResult finishAndAwait() {
        ensureOpen();
        doneSentByCaller = true;
        flushPendingOutputWithRetry();

        try {
            return completionFuture.get(config.drainTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            StreamProtocolException timeoutEx = new StreamProtocolException(
                    StreamWireErrorCode.DECODE_TIMEOUT,
                    "Timed out waiting for server 'complete' message after sending Done",
                    ex);
            completionFuture.completeExceptionally(timeoutEx);
            close();
            throw timeoutEx;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            close();
            throw new IllegalStateException("Interrupted while awaiting stream completion", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Stream recognition failed", cause);
        }
    }

    public CompletableFuture<ClientTranscriptResult> completionFuture() {
        return completionFuture;
    }

    @Override
    public void close() {
        if (!closedByCaller.compareAndSet(false, true)) {
            return;
        }
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(true);
        }
        scheduler.shutdownNow();
        WebSocket ws;
        synchronized (transportLock) {
            ws = this.activeSocket;
            this.activeSocket = null;
            pendingUtteranceReplay.reset();
            sentReplayOffset = 0;
        }
        if (ws != null) {
            try {
                if (!ws.isOutputClosed()) {
                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "client closed")
                            .orTimeout(1, TimeUnit.SECONDS)
                            .exceptionally(ignored -> null)
                            .join();
                }
            } catch (Exception ignored) {
                ws.abort();
            }
        }
        if (!completionFuture.isDone()) {
            completionFuture.cancel(false);
        }
    }

    private void openSocketOnce(boolean isReconnect) {
        long gen = connectionGeneration.incrementAndGet();
        URI connectUri = buildAuthenticatedUri();
        WebSocket.Builder builder = httpClient.newWebSocketBuilder()
                .connectTimeout(config.connectTimeout());

        if (hasToken() && config.authMode() == AuthMode.BEARER_HEADER) {
            builder.header("Authorization", "Bearer " + config.authToken().trim());
        }

        SocketFrameListener frameListener = new SocketFrameListener(gen);
        WebSocket ws;
        try {
            ws = builder.buildAsync(connectUri, frameListener)
                    .get(config.connectTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while connecting to " + connectUri, ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("Timed out connecting to " + connectUri, ex);
        } catch (ExecutionException ex) {
            throw translateHandshakeException(ex.getCause());
        }

        lastInboundNanos.set(System.nanoTime());

        synchronized (transportLock) {
            this.activeSocket = ws;
            this.sentReplayOffset = 0;
            this.doneTransmittedOnCurrentSocket = false;
            if (config.shouldSendConfigFrame()) {
                String configJson = codec.encodeConfigFrame(config.sampleRate(), config.sampleFormat());
                awaitSend(ws.sendText(configJson, true));
            }
            if (isReconnect) {
                flushUnsentLocked(ws);
            }
        }
    }

    private void flushPendingOutputWithRetry() {
        while (!closedByCaller.get() && !completionFuture.isDone()) {
            if (!reconnecting.get()) {
                long genSnapshot = connectionGeneration.get();
                try {
                    boolean allFlushed = false;
                    synchronized (transportLock) {
                        WebSocket ws = this.activeSocket;
                        if (ws != null && !ws.isOutputClosed() && !reconnecting.get()) {
                            flushUnsentLocked(ws);
                            allFlushed = true;
                        }
                    }
                    if (allFlushed) {
                        return;
                    }
                } catch (RuntimeException sendErr) {
                    if (!config.reconnectEnabled() || completionFuture.isDone() || closedByCaller.get()) {
                        throw sendErr;
                    }
                    triggerReconnectAsync(genSnapshot, 1006, sendErr);
                }
            }
            sleepInterruptibly(25L);
        }

        if (completionFuture.isCompletedExceptionally()) {
            try {
                completionFuture.join();
            } catch (CompletionException ce) {
                if (ce.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw ce;
            }
        }
    }

    private void flushUnsentLocked(WebSocket ws) {
        byte[] allPending = pendingUtteranceReplay.toByteArray();
        while (sentReplayOffset < allPending.length) {
            int len = Math.min(REPLAY_FRAME_CHUNK_BYTES, allPending.length - sentReplayOffset);
            awaitSend(ws.sendBinary(ByteBuffer.wrap(allPending, sentReplayOffset, len), true));
            sentReplayOffset += len;
        }
        if (doneSentByCaller && !doneTransmittedOnCurrentSocket) {
            awaitSend(ws.sendText("Done", true));
            doneTransmittedOnCurrentSocket = true;
        }
    }

    private void startHeartbeatLoop() {
        long intervalMs = config.heartbeatInterval().toMillis();
        if (intervalMs <= 0L) {
            return;
        }
        this.heartbeatFuture = scheduler.scheduleAtFixedRate(() -> {
            if (closedByCaller.get() || completionFuture.isDone() || reconnecting.get()) {
                return;
            }
            WebSocket ws = this.activeSocket;
            if (ws == null || ws.isOutputClosed()) {
                return;
            }
            long silentMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastInboundNanos.get());
            long timeoutMs = config.heartbeatTimeout().toMillis();
            if (timeoutMs > 0L && silentMs > timeoutMs) {
                log.warn("WebSocket peer unresponsive for {}ms (> {}ms), triggering reconnect", silentMs, timeoutMs);
                long gen = connectionGeneration.get();
                ws.abort();
                triggerReconnectAsync(gen, 1006, new TimeoutException("WebSocket heartbeat pong timeout"));
                return;
            }
            synchronized (transportLock) {
                if (this.activeSocket == ws && !ws.isOutputClosed() && !reconnecting.get()) {
                    try {
                        if (!doneTransmittedOnCurrentSocket) {
                            ws.sendText("", true);
                        }
                        ws.sendPing(ByteBuffer.wrap(new byte[]{0x1}));
                    } catch (RuntimeException ex) {
                        log.debug("Heartbeat send failed: {}", ex.getMessage());
                    }
                }
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void triggerReconnectAsync(long failedGeneration, int closeCode, Throwable cause) {
        if (closedByCaller.get() || completionFuture.isDone()) {
            return;
        }
        if (!isRetryableClose(closeCode, terminalErrorEvent)) {
            failTerminal(closeCode, cause);
            return;
        }
        if (!config.reconnectEnabled() || reconnectAttemptsUsed.get() >= config.maxReconnectAttempts()) {
            failTerminal(closeCode, cause);
            return;
        }
        if (connectionGeneration.get() != failedGeneration) {
            return;
        }
        if (!reconnecting.compareAndSet(false, true)) {
            return;
        }

        scheduler.execute(() -> {
            try {
                while (!closedByCaller.get() && !completionFuture.isDone()) {
                    int attempt = reconnectAttemptsUsed.incrementAndGet();
                    if (attempt > config.maxReconnectAttempts()) {
                        failTerminal(closeCode, cause);
                        return;
                    }
                    long delayMs = computeBackoffMillis(attempt);
                    log.warn("WebSocket disconnected (code={}), scheduling reconnect attempt {}/{} in {}ms",
                            closeCode, attempt, config.maxReconnectAttempts(), delayMs);
                    listener.onReconnecting(attempt, delayMs, cause);
                    sleepInterruptibly(delayMs);
                    if (closedByCaller.get() || completionFuture.isDone()) {
                        return;
                    }
                    try {
                        terminalErrorEvent = null;
                        openSocketOnce(true);
                        log.info("WebSocket successfully reconnected on attempt {}", attempt);
                        listener.onReconnected(attempt);
                        return;
                    } catch (RuntimeException reconnectErr) {
                        if (!shouldRetryConnectFailure(reconnectErr)
                                || reconnectAttemptsUsed.get() >= config.maxReconnectAttempts()) {
                            failTerminal(closeCode, reconnectErr);
                            return;
                        }
                    }
                }
            } finally {
                reconnecting.set(false);
            }
        });
    }

    private void failTerminal(int closeCode, Throwable cause) {
        if (completionFuture.isDone()) {
            return;
        }
        StreamEvent err = this.terminalErrorEvent;
        if (err != null) {
            StreamWireErrorCode wire = mapWireCode(err.code(), closeCode);
            completionFuture.completeExceptionally(new StreamProtocolException(wire, err.message(), cause));
        } else if (cause instanceof StreamProtocolException spe) {
            completionFuture.completeExceptionally(spe);
        } else {
            StreamWireErrorCode wire = closeCode == 1009
                    ? StreamWireErrorCode.MESSAGE_TOO_BIG
                    : StreamWireErrorCode.DECODE_ERROR;
            String msg = cause != null && cause.getMessage() != null
                    ? cause.getMessage()
                    : ("WebSocket closed unexpectedly with code " + closeCode);
            completionFuture.completeExceptionally(new StreamProtocolException(wire, msg, cause));
        }
    }

    private void handleServerEvent(StreamEvent event) {
        switch (event.type()) {
            case StreamEvent.TYPE_READY -> {
                if (event.sessionId() != null) {
                    latestSessionId = event.sessionId();
                }
                listener.onReady(event);
            }
            case StreamEvent.TYPE_PARTIAL -> listener.onPartial(event);
            case StreamEvent.TYPE_FINAL -> {
                synchronized (transportLock) {
                    preservedSegmentTexts.add(event.text());
                    int width = config.sampleFormat().bytesPerSample();
                    double finalizedSec = (double) pendingUtteranceReplay.size() / ((double) config.sampleRate() * width);
                    accumulatedPriorDuration += finalizedSec;
                    pendingUtteranceReplay.reset();
                    sentReplayOffset = 0;
                }
                listener.onFinal(event);
            }
            case StreamEvent.TYPE_COMPLETE -> {
                if (event.sessionId() != null) {
                    latestSessionId = event.sessionId();
                }
                listener.onComplete(event);
                completeTranscriptResult(event);
            }
            case StreamEvent.TYPE_ERROR -> {
                this.terminalErrorEvent = event;
                log.warn("Received server error frame: code={}, message={}", event.code(), event.message());
                listener.onError(event);
                if (!isRetryableErrorCode(event.code())) {
                    StreamWireErrorCode wire = mapWireCode(event.code(), 1003);
                    completionFuture.completeExceptionally(new StreamProtocolException(wire, event.message()));
                }
            }
            default -> log.warn("Ignoring unknown server event type: {}", event.type());
        }
    }

    private void completeTranscriptResult(StreamEvent completeEvent) {
        List<StreamSegment> mergedSegments = new ArrayList<>();
        synchronized (transportLock) {
            if (!preservedSegmentTexts.isEmpty()) {
                for (int i = 0; i < preservedSegmentTexts.size(); i++) {
                    mergedSegments.add(new StreamSegment(i, preservedSegmentTexts.get(i)));
                }
            } else if (completeEvent.segments() != null) {
                mergedSegments.addAll(completeEvent.segments());
            }
            pendingUtteranceReplay.reset();
            sentReplayOffset = 0;
        }
        StringBuilder fullText = new StringBuilder();
        for (StreamSegment seg : mergedSegments) {
            fullText.append(seg.text());
        }
        double sessionDuration = completeEvent.duration() != null ? completeEvent.duration() : 0.0d;
        double totalDuration = reconnectAttemptsUsed.get() == 0
                ? sessionDuration
                : Math.max(sessionDuration, accumulatedPriorDuration);

        if (!config.compatEndpoint()) {
            completionFuture.complete(new ClientTranscriptResult(
                    latestSessionId,
                    fullText.toString(),
                    mergedSegments,
                    Math.round(totalDuration * 1000.0d) / 1000.0d,
                    1000,
                    false,
                    reconnectAttemptsUsed.get()));
        } else {
            this.pendingCompatResult = new ClientTranscriptResult(
                    latestSessionId,
                    fullText.toString(),
                    mergedSegments,
                    Math.round(totalDuration * 1000.0d) / 1000.0d,
                    1000,
                    false,
                    reconnectAttemptsUsed.get());
        }
    }

    private void appendReplayBufferLocked(byte[] chunk) {
        if (config.maxReplayBufferBytes() <= 0) {
            return;
        }
        if (pendingUtteranceReplay.size() + chunk.length <= config.maxReplayBufferBytes()) {
            pendingUtteranceReplay.writeBytes(chunk);
        } else if (chunk.length <= config.maxReplayBufferBytes()) {
            byte[] existing = pendingUtteranceReplay.toByteArray();
            int drop = (existing.length + chunk.length) - config.maxReplayBufferBytes();
            int keep = existing.length - drop;
            pendingUtteranceReplay.reset();
            if (keep > 0) {
                pendingUtteranceReplay.write(existing, drop, keep);
            }
            pendingUtteranceReplay.writeBytes(chunk);
            sentReplayOffset = Math.max(0, sentReplayOffset - drop);
        }
    }

    private URI buildAuthenticatedUri() {
        URI base = config.endpointUri();
        if (!hasToken() || config.authMode() != AuthMode.QUERY_PARAM) {
            return base;
        }
        String encoded = URLEncoder.encode(config.authToken().trim(), StandardCharsets.UTF_8);
        String rawQuery = base.getRawQuery();
        String newQuery = (rawQuery == null || rawQuery.isEmpty())
                ? ("token=" + encoded)
                : (rawQuery + "&token=" + encoded);
        return URI.create(
                base.getScheme()
                        + "://"
                        + base.getRawAuthority()
                        + (base.getRawPath() == null || base.getRawPath().isEmpty() ? "/" : base.getRawPath())
                        + "?"
                        + newQuery);
    }

    private boolean hasToken() {
        return config.authToken() != null && !config.authToken().isBlank();
    }

    private void ensureOpen() {
        if (closedByCaller.get()) {
            throw new IllegalStateException("AsrWebSocketClient is already closed");
        }
    }

    private long computeBackoffMillis(int attempt) {
        long base = Math.max(20L, config.initialReconnectBackoff().toMillis());
        long max = Math.max(base, config.maxReconnectBackoff().toMillis());
        long exp = base * (1L << Math.min(10, Math.max(0, attempt - 1)));
        return Math.min(max, exp);
    }

    private static boolean shouldRetryConnectFailure(RuntimeException ex) {
        if (ex instanceof StreamProtocolException spe) {
            return spe.wireErrorCode() == StreamWireErrorCode.SERVER_BUSY;
        }
        return true;
    }

    private static boolean isRetryableClose(int closeCode, StreamEvent err) {
        if (closeCode == 1000) {
            return false;
        }
        if (closeCode == 1003 || closeCode == 1008 || closeCode == 1009) {
            return false;
        }
        if (err != null && !isRetryableErrorCode(err.code())) {
            return false;
        }
        return true;
    }

    private static boolean isRetryableErrorCode(String code) {
        if (code == null) {
            return true;
        }
        return switch (code) {
            case "unauthorized", "bad_config", "bad_message", "bad_audio", "message_too_big" -> false;
            default -> true;
        };
    }

    private static StreamWireErrorCode mapWireCode(String code, int fallbackCloseCode) {
        if (code != null) {
            for (StreamWireErrorCode item : StreamWireErrorCode.values()) {
                if (item.wireCode().equals(code)) {
                    return item;
                }
            }
        }
        return switch (fallbackCloseCode) {
            case 1008 -> StreamWireErrorCode.UNAUTHORIZED;
            case 1009 -> StreamWireErrorCode.MESSAGE_TOO_BIG;
            case 1013 -> StreamWireErrorCode.SERVER_BUSY;
            case 1003 -> StreamWireErrorCode.BAD_MESSAGE;
            default -> StreamWireErrorCode.DECODE_ERROR;
        };
    }

    private static RuntimeException translateHandshakeException(Throwable cause) {
        if (cause instanceof WebSocketHandshakeException hs) {
            int status = hs.getResponse().statusCode();
            if (status == 503) {
                return new StreamProtocolException(
                        StreamWireErrorCode.SERVER_BUSY,
                        "WebSocket handshake rejected with HTTP 503 (model still loading)",
                        hs);
            }
            if (status == 401 || status == 403) {
                return new StreamProtocolException(
                        StreamWireErrorCode.UNAUTHORIZED,
                        "WebSocket handshake rejected with HTTP " + status,
                        hs);
            }
        }
        if (cause instanceof RuntimeException re) {
            return re;
        }
        return new IllegalStateException("WebSocket handshake failed: " + (cause != null ? cause.getMessage() : ""), cause);
    }

    private static void awaitSend(CompletableFuture<WebSocket> future) {
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending WebSocket frame", e);
        } catch (TimeoutException e) {
            throw new IllegalStateException("Timed out sending WebSocket frame", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Failed sending WebSocket frame", e.getCause());
        }
    }

    private static void sleepInterruptibly(long millis) {
        try {
            Thread.sleep(Math.max(1L, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class SocketFrameListener implements WebSocket.Listener {

        private final long generation;
        private final StringBuilder textAccumulator = new StringBuilder();

        private SocketFrameListener(long generation) {
            this.generation = generation;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            lastInboundNanos.set(System.nanoTime());
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (connectionGeneration.get() != generation) {
                return null;
            }
            lastInboundNanos.set(System.nanoTime());
            textAccumulator.append(data);
            if (last) {
                String fullText = textAccumulator.toString();
                textAccumulator.setLength(0);
                if (StreamEvent.OFFICIAL_DONE_TEXT.equals(fullText)) {
                    compatDoneObserved = true;
                    listener.onCompatDone();
                    ClientTranscriptResult pending = pendingCompatResult;
                    if (pending != null && !completionFuture.isDone()) {
                        completionFuture.complete(new ClientTranscriptResult(
                                pending.sessionId(),
                                pending.fullText(),
                                pending.segments(),
                                pending.durationSeconds(),
                                1000,
                                true,
                                reconnectAttemptsUsed.get()));
                    }
                } else if (!fullText.isBlank()) {
                    try {
                        StreamEvent event = codec.decodeServerEvent(fullText);
                        handleServerEvent(event);
                    } catch (RuntimeException ex) {
                        completionFuture.completeExceptionally(ex);
                    }
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            lastInboundNanos.set(System.nanoTime());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            lastInboundNanos.set(System.nanoTime());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (connectionGeneration.get() != generation) {
                return null;
            }
            listener.onClosed(statusCode, reason == null ? "" : reason);

            ClientTranscriptResult pending = pendingCompatResult;
            if (statusCode == 1000 && pending != null && !completionFuture.isDone()) {
                completionFuture.complete(new ClientTranscriptResult(
                        pending.sessionId(),
                        pending.fullText(),
                        pending.segments(),
                        pending.durationSeconds(),
                        statusCode,
                        compatDoneObserved,
                        reconnectAttemptsUsed.get()));
                return null;
            }

            if (!completionFuture.isDone() && !closedByCaller.get()) {
                triggerReconnectAsync(
                        generation,
                        statusCode,
                        new IllegalStateException("Server closed WebSocket with code " + statusCode + ": " + reason));
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (connectionGeneration.get() != generation) {
                return;
            }
            if (!completionFuture.isDone() && !closedByCaller.get()) {
                triggerReconnectAsync(generation, 1006, error);
            }
        }
    }
}
