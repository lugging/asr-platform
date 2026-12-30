package com.example.asr.web.ws;

import com.example.asr.application.port.input.StreamingAsrUseCase;
import com.example.asr.application.stream.StreamingSessionHandle;
import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamWireErrorCode;
import com.example.asr.web.ws.StreamMessageCodec.ParsedTextFrame;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

/**
 * WebSocket protocol handler implementing both `/v1/asr/stream` (main protocol) and
 * `/` (official sherpa-onnx compat endpoint) according to API.md:
 * - Bearer header & `?token=` auth (`unauthorized` + 1008)
 * - Concurrency limit (`server_busy` + 1013) & immediate slot release on disconnect
 * - Config / Ready / Audio / Heartbeat / Done state machine
 * - Partial frame reassembly with strict `max_message_size` check (1009 without JSON error)
 * - Empty text heartbeat + RFC 6455 Ping/Pong keepalive + idle session reaper
 * - Drain timeout protection (`decode_timeout` + 1011)
 */
public final class AsrStreamWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger("asr.ws");

    private final StreamingAsrUseCase streamingUseCase;
    private final StreamMessageCodec codec;
    private final WebSocketProtocolSettings settings;
    private final ConcurrentMap<String, ClientConnection> activeConnections = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor timers;

    public AsrStreamWebSocketHandler(
            StreamingAsrUseCase streamingUseCase,
            StreamMessageCodec codec,
            WebSocketProtocolSettings settings) {
        this.streamingUseCase = Objects.requireNonNull(streamingUseCase, "streamingUseCase must not be null");
        this.codec = Objects.requireNonNull(codec, "codec must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
        this.timers = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, "asr-ws-timer");
            t.setDaemon(true);
            return t;
        });
        this.timers.setRemoveOnCancelPolicy(true);
    }

    @Override
    public boolean supportsPartialMessages() {
        return true;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession wsSession) {
        boolean compat = isCompatEndpoint(wsSession);
        ClientConnection conn = new ClientConnection(wsSession, compat);

        if (!AsrWebSocketAuthenticator.isAuthorized(wsSession, settings.authTokens())) {
            streamingUseCase.recordUnauthorizedConnection();
            log.warn("WebSocket unauthorized connection rejected: wsId={}, uri={}",
                    wsSession.getId(), wsSession.getUri());
            conn.rejectBeforeQuota(
                    StreamWireErrorCode.UNAUTHORIZED.closeCode(),
                    StreamWireErrorCode.UNAUTHORIZED.wireCode(),
                    "missing or invalid token");
            return;
        }

        if (!streamingUseCase.tryAcquireConnectionSlot()) {
            log.warn("WebSocket connection rejected (server_busy): wsId={}, maxConnections={}",
                    wsSession.getId(), settings.maxConnections());
            conn.rejectBeforeQuota(
                    StreamWireErrorCode.SERVER_BUSY.closeCode(),
                    StreamWireErrorCode.SERVER_BUSY.wireCode(),
                    "too many concurrent connections, try again later");
            return;
        }

        conn.markQuotaAcquired();
        activeConnections.put(wsSession.getId(), conn);

        try {
            conn.initializeEngineSession();
        } catch (StreamProtocolException ex) {
            conn.failWithError(ex.wireCode(), ex.closeCode(), ex.getMessage());
            return;
        } catch (RuntimeException ex) {
            log.error("Failed to open streaming ASR session for wsId={}", wsSession.getId(), ex);
            conn.failWithError(
                    StreamWireErrorCode.DECODE_ERROR.wireCode(),
                    StreamWireErrorCode.DECODE_ERROR.closeCode(),
                    "failed to initialize recognition session");
        }
    }

    @Override
    public void handleMessage(WebSocketSession wsSession, WebSocketMessage<?> message) throws Exception {
        ClientConnection conn = activeConnections.get(wsSession.getId());
        if (conn == null || conn.isEnded()) {
            return;
        }
        conn.touchActivity();
        super.handleMessage(wsSession, message);
    }

    @Override
    protected void handleTextMessage(WebSocketSession wsSession, TextMessage message) {
        ClientConnection conn = activeConnections.get(wsSession.getId());
        if (conn == null || conn.isEnded()) {
            return;
        }
        conn.onTextFragment(message);
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession wsSession, BinaryMessage message) {
        ClientConnection conn = activeConnections.get(wsSession.getId());
        if (conn == null || conn.isEnded()) {
            return;
        }
        conn.onBinaryFragment(message);
    }

    @Override
    protected void handlePongMessage(WebSocketSession wsSession, PongMessage message) {
        ClientConnection conn = activeConnections.get(wsSession.getId());
        if (conn != null) {
            conn.touchActivity();
            log.debug("session {}: received WebSocket Pong keepalive", conn.sessionId);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession wsSession, CloseStatus status) {
        ClientConnection conn = activeConnections.remove(wsSession.getId());
        if (conn != null) {
            log.debug("session {}: client connection closed (code={}, reason={})",
                    conn.sessionId, status.getCode(), status.getReason());
            conn.cleanupOnDisconnect();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession wsSession, Throwable exception) {
        ClientConnection conn = activeConnections.remove(wsSession.getId());
        if (conn != null) {
            log.debug("session {}: WebSocket transport error: {}", conn.sessionId, exception.getMessage());
            conn.cleanupOnDisconnect();
        }
    }

    @PreDestroy
    public void shutdown() {
        for (ClientConnection conn : activeConnections.values()) {
            conn.closeTransportQuietly(CloseStatus.GOING_AWAY.getCode(), "server shutting down");
            conn.cleanupOnDisconnect();
        }
        activeConnections.clear();
        timers.shutdownNow();
    }

    private boolean isCompatEndpoint(WebSocketSession wsSession) {
        if (wsSession.getUri() == null || wsSession.getUri().getPath() == null) {
            return false;
        }
        return !settings.wsPath().equals(wsSession.getUri().getPath());
    }

    private final class ClientConnection implements StreamingSessionHandle.Listener {

        private final WebSocketSession wsSession;
        private final boolean compat;
        private final String sessionId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        private final Object sendLock = new Object();
        private final Object stateLock = new Object();

        private final AtomicBoolean ended = new AtomicBoolean(false);
        private final AtomicBoolean quotaAcquired = new AtomicBoolean(false);
        private final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());

        private ByteArrayOutputStream partialBinaryBuffer;
        private StringBuilder partialTextBuffer;
        private int partialTextBytes;

        private StreamingSessionHandle sessionHandle;
        private int sampleRate;
        private StreamSampleFormat sampleFormat;
        private boolean readyAnnounced = false;
        private boolean configReceived = false;
        private boolean audioStarted = false;
        private boolean doneReceived = false;

        private ScheduledFuture<?> greetingFuture;
        private ScheduledFuture<?> drainTimeoutFuture;
        private ScheduledFuture<?> keepaliveFuture;

        private ClientConnection(WebSocketSession wsSession, boolean compat) {
            this.wsSession = wsSession;
            this.compat = compat;
            this.sampleRate = Math.max(8000, streamingUseCase.modelDescriptor().sampleRate());
            this.sampleFormat = compat ? StreamSampleFormat.FLOAT32 : StreamSampleFormat.INT16;
        }

        void markQuotaAcquired() {
            quotaAcquired.set(true);
        }

        boolean isEnded() {
            return ended.get();
        }

        void touchActivity() {
            lastActivityNanos.set(System.nanoTime());
        }

        void initializeEngineSession() {
            this.sessionHandle = streamingUseCase.openSession(sessionId, sampleRate, sampleFormat, this);
            if (!compat) {
                long delayMs = Math.max(0L, settings.readyGreetingDelay().toMillis());
                if (delayMs == 0L) {
                    announceReadyIfNeeded();
                } else {
                    this.greetingFuture = timers.schedule(
                            this::announceReadyIfNeeded,
                            delayMs,
                            TimeUnit.MILLISECONDS);
                }
            }
            long pingMs = settings.serverPingInterval().toMillis();
            if (pingMs > 0L) {
                this.keepaliveFuture = timers.scheduleAtFixedRate(
                        this::runKeepaliveCheck,
                        pingMs,
                        pingMs,
                        TimeUnit.MILLISECONDS);
            }
        }

        void onTextFragment(TextMessage message) {
            if (doneReceived || ended.get()) {
                return;
            }
            String chunk = message.getPayload();
            int chunkBytes = chunk.getBytes(StandardCharsets.UTF_8).length;
            if (message.isLast() && partialTextBuffer == null) {
                if (chunkBytes > settings.maxMessageSize()) {
                    exceedMaxMessageSize(chunkBytes);
                    return;
                }
                handleCompleteTextMessage(chunk);
                return;
            }

            if (partialTextBuffer == null) {
                partialTextBuffer = new StringBuilder();
                partialTextBytes = 0;
            }
            partialTextBytes += chunkBytes;
            if (partialTextBytes > settings.maxMessageSize()) {
                partialTextBuffer = null;
                partialTextBytes = 0;
                exceedMaxMessageSize(partialTextBytes);
                return;
            }
            partialTextBuffer.append(chunk);
            if (message.isLast()) {
                String fullText = partialTextBuffer.toString();
                partialTextBuffer = null;
                partialTextBytes = 0;
                handleCompleteTextMessage(fullText);
            }
        }

        void onBinaryFragment(BinaryMessage message) {
            if (doneReceived || ended.get()) {
                return;
            }
            ByteBuffer payload = message.getPayload();
            int len = payload.remaining();
            if (message.isLast() && partialBinaryBuffer == null) {
                if (len > settings.maxMessageSize()) {
                    exceedMaxMessageSize(len);
                    return;
                }
                if (len == 0) {
                    return;
                }
                byte[] bytes = new byte[len];
                payload.get(bytes);
                handleCompleteBinaryMessage(bytes);
                return;
            }

            if (partialBinaryBuffer == null) {
                partialBinaryBuffer = new ByteArrayOutputStream(Math.min(settings.maxMessageSize(), Math.max(4096, len * 2)));
            }
            if (partialBinaryBuffer.size() + len > settings.maxMessageSize()) {
                int attempted = partialBinaryBuffer.size() + len;
                partialBinaryBuffer = null;
                exceedMaxMessageSize(attempted);
                return;
            }
            byte[] slice = new byte[len];
            payload.get(slice);
            partialBinaryBuffer.writeBytes(slice);
            if (message.isLast()) {
                byte[] fullBytes = partialBinaryBuffer.toByteArray();
                partialBinaryBuffer = null;
                if (fullBytes.length > 0) {
                    handleCompleteBinaryMessage(fullBytes);
                }
            }
        }

        private void handleCompleteTextMessage(String text) {
            try {
                ParsedTextFrame parsed;
                synchronized (stateLock) {
                    parsed = codec.parseTextFrame(text, sampleRate, sampleFormat);
                }
                switch (parsed.kind()) {
                    case HEARTBEAT -> log.debug("session {}: ignoring empty text frame (heartbeat)", sessionId);
                    case CONFIG -> applyConfigFrame(parsed.sampleRate(), parsed.sampleFormat());
                    case DONE -> handleDoneFrame();
                }
            } catch (StreamProtocolException ex) {
                streamingUseCase.recordProtocolError();
                log.warn("session {}: protocol error ({}): {}", sessionId, ex.wireCode(), ex.getMessage());
                failWithError(ex.wireCode(), ex.closeCode(), ex.getMessage());
            } catch (RuntimeException ex) {
                streamingUseCase.recordDecodeError();
                log.error("session {}: unexpected error handling text frame", sessionId, ex);
                failWithError(
                        StreamWireErrorCode.DECODE_ERROR.wireCode(),
                        StreamWireErrorCode.DECODE_ERROR.closeCode(),
                        "internal server error");
            }
        }

        private void applyConfigFrame(int newSampleRate, StreamSampleFormat newFormat) {
            synchronized (stateLock) {
                if (audioStarted || doneReceived || configReceived) {
                    throw new StreamProtocolException(
                            StreamWireErrorCode.BAD_MESSAGE,
                            "config frames are only allowed as the first message before audio; send 'Done' to finish");
                }
                sessionHandle.reconfigureBeforeAudio(newSampleRate, newFormat);
                this.sampleRate = newSampleRate;
                this.sampleFormat = newFormat;
                this.configReceived = true;
                log.info("session {}: received config frame sample_rate={} sample_format={}",
                        sessionId, newSampleRate, newFormat.wireName());
            }
            announceReadyIfNeeded();
        }

        private void handleDoneFrame() {
            synchronized (stateLock) {
                if (doneReceived || ended.get()) {
                    return;
                }
                doneReceived = true;
            }
            announceReadyIfNeeded();
            long drainMs = Math.max(100L, settings.drainTimeout().toMillis());
            this.drainTimeoutFuture = timers.schedule(() -> {
                if (!ended.get()) {
                    streamingUseCase.recordDecodeError();
                    log.error("session {}: timed out while draining pending audio after {}ms", sessionId, drainMs);
                    failWithError(
                            StreamWireErrorCode.DECODE_TIMEOUT.wireCode(),
                            StreamWireErrorCode.DECODE_TIMEOUT.closeCode(),
                            "audio drain timed out");
                }
            }, drainMs, TimeUnit.MILLISECONDS);
            sessionHandle.submitEnd();
        }

        private void handleCompleteBinaryMessage(byte[] data) {
            try {
                StreamSampleFormat formatSnapshot;
                synchronized (stateLock) {
                    if (doneReceived || ended.get()) {
                        return;
                    }
                    formatSnapshot = this.sampleFormat;
                }
                streamingUseCase.validateAudioFrameOnArrival(data, formatSnapshot);
                announceReadyIfNeeded();
                synchronized (stateLock) {
                    audioStarted = true;
                }
                sessionHandle.submitAudio(data);
            } catch (StreamProtocolException ex) {
                streamingUseCase.recordProtocolError();
                log.warn("session {}: invalid audio frame ({}): {}", sessionId, ex.wireCode(), ex.getMessage());
                failWithError(ex.wireCode(), ex.closeCode(), ex.getMessage());
            } catch (RuntimeException ex) {
                streamingUseCase.recordDecodeError();
                log.error("session {}: unexpected error handling binary audio frame", sessionId, ex);
                failWithError(
                        StreamWireErrorCode.DECODE_ERROR.wireCode(),
                        StreamWireErrorCode.DECODE_ERROR.closeCode(),
                        "audio decoding failed");
            }
        }

        private void announceReadyIfNeeded() {
            if (compat || ended.get()) {
                return;
            }
            StreamEvent readyEvent;
            synchronized (stateLock) {
                if (readyAnnounced || ended.get()) {
                    return;
                }
                readyAnnounced = true;
                if (greetingFuture != null) {
                    greetingFuture.cancel(false);
                }
                readyEvent = StreamEvent.ready(sessionId, sampleRate, sampleFormat);
            }
            try {
                sendTextLocked(codec.encodeEvent(readyEvent), true);
            } catch (IOException ex) {
                log.debug("session {}: failed to send ready frame: {}", sessionId, ex.getMessage());
                cleanupOnDisconnect();
            }
        }

        private void exceedMaxMessageSize(int attemptedBytes) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            streamingUseCase.recordProtocolError();
            log.warn("session {}: frame size {} exceeds max_message_size {}, closing with 1009",
                    sessionId, attemptedBytes, settings.maxMessageSize());
            releaseResources();
            // Per API.md section 3.2 & 5.2: close directly with 1009 without sending an `error` JSON message
            closeTransportQuietly(StreamWireErrorCode.MESSAGE_TOO_BIG.closeCode(), "message too big");
        }

        private void runKeepaliveCheck() {
            if (ended.get() || !wsSession.isOpen()) {
                return;
            }
            long idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastActivityNanos.get());
            long maxIdleMs = settings.idleTimeout().toMillis();
            if (maxIdleMs > 0L && idleMs > maxIdleMs) {
                log.warn("session {}: idle timeout ({}ms > {}ms), closing session", sessionId, idleMs, maxIdleMs);
                if (ended.compareAndSet(false, true)) {
                    releaseResources();
                    closeTransportQuietly(CloseStatus.SESSION_NOT_RELIABLE.getCode(), "idle timeout");
                }
                return;
            }
            synchronized (sendLock) {
                if (!ended.get() && wsSession.isOpen()) {
                    try {
                        wsSession.sendMessage(new PingMessage(ByteBuffer.wrap(new byte[]{1})));
                    } catch (IOException ex) {
                        log.debug("session {}: ping keepalive failed: {}", sessionId, ex.getMessage());
                        cleanupOnDisconnect();
                    }
                }
            }
        }

        void rejectBeforeQuota(int closeCode, String errorCode, String message) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            String json = codec.encodeEvent(StreamEvent.error(0, errorCode, message));
            synchronized (sendLock) {
                try {
                    if (wsSession.isOpen()) {
                        sendTextLocked(json, true);
                    }
                } catch (IOException ignored) {
                    // Best effort before closing
                } finally {
                    closeTransportQuietly(closeCode, truncateReason(message));
                }
            }
        }

        void failWithError(String errorCode, int closeCode, String message) {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            int seg = sessionHandle != null ? sessionHandle.currentSegment() : 0;
            String json = codec.encodeEvent(StreamEvent.error(seg, errorCode, message));
            releaseResources();
            synchronized (sendLock) {
                try {
                    if (wsSession.isOpen()) {
                        sendTextLocked(json, true);
                    }
                } catch (IOException ignored) {
                    // Client may have already disconnected
                } finally {
                    closeTransportQuietly(closeCode, truncateReason(message));
                }
            }
        }

        @Override
        public void onEvent(StreamEvent event) {
            if (ended.get()) {
                return;
            }
            announceReadyIfNeeded();
            String json = codec.encodeEvent(event);
            try {
                sendTextLocked(json, true);
            } catch (IOException ex) {
                throw new IllegalStateException("WebSocket send failed", ex);
            }
        }

        @Override
        public void onStreamCompleted() {
            if (!ended.compareAndSet(false, true)) {
                return;
            }
            releaseResources();
            synchronized (sendLock) {
                try {
                    if (compat && wsSession.isOpen()) {
                        sendTextLocked(StreamEvent.OFFICIAL_DONE_TEXT, false);
                    }
                } catch (IOException ex) {
                    log.debug("session {}: failed sending compat Done!: {}", sessionId, ex.getMessage());
                } finally {
                    closeTransportQuietly(CloseStatus.NORMAL.getCode(), null);
                }
            }
        }

        @Override
        public void onStreamFailed(String wireErrorCode, int closeCode, String message) {
            failWithError(wireErrorCode, closeCode, message);
        }

        void cleanupOnDisconnect() {
            if (ended.compareAndSet(false, true)) {
                releaseResources();
            } else {
                // Ensure quota is released even if `ended` was set first
                releaseQuotaOnce();
            }
        }

        private void releaseResources() {
            if (greetingFuture != null) {
                greetingFuture.cancel(false);
            }
            if (drainTimeoutFuture != null) {
                drainTimeoutFuture.cancel(false);
            }
            if (keepaliveFuture != null) {
                keepaliveFuture.cancel(false);
            }
            activeConnections.remove(wsSession.getId(), this);
            if (sessionHandle != null) {
                sessionHandle.close();
            }
            releaseQuotaOnce();
        }

        private void releaseQuotaOnce() {
            if (quotaAcquired.compareAndSet(true, false)) {
                streamingUseCase.releaseConnectionSlot();
            }
        }

        private void sendTextLocked(String payload, boolean countAsProtocolMessage) throws IOException {
            synchronized (sendLock) {
                if (wsSession.isOpen()) {
                    wsSession.sendMessage(new TextMessage(payload));
                    if (countAsProtocolMessage) {
                        streamingUseCase.recordMessageSent();
                    }
                }
            }
        }

        void closeTransportQuietly(int closeCode, String reason) {
            synchronized (sendLock) {
                try {
                    if (wsSession.isOpen()) {
                        CloseStatus status = (reason == null || reason.isBlank())
                                ? new CloseStatus(closeCode)
                                : new CloseStatus(closeCode, truncateReason(reason));
                        wsSession.close(status);
                    }
                } catch (Exception ignored) {
                    // Underlying socket already closed by peer
                }
            }
        }

        private static String truncateReason(String message) {
            if (message == null) {
                return "";
            }
            byte[] utf8 = message.getBytes(StandardCharsets.UTF_8);
            if (utf8.length <= 120) {
                return message;
            }
            // RFC 6455 close reason payload max is 123 bytes (2 bytes status + <=123 bytes UTF-8)
            int end = Math.min(message.length(), 40);
            return message.substring(0, end);
        }
    }
}
