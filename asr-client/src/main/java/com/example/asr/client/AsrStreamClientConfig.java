package com.example.asr.client;

import com.example.asr.core.stream.StreamSampleFormat;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/**
 * Configuration for {@link AsrWebSocketClient}, covering authentication, audio format,
 * heartbeat keepalive, exponential-backoff reconnection and utterance replay limits.
 */
public record AsrStreamClientConfig(
        URI endpointUri,
        String authToken,
        AuthMode authMode,
        int sampleRate,
        StreamSampleFormat sampleFormat,
        boolean compatEndpoint,
        boolean alwaysSendConfigFrame,
        Duration connectTimeout,
        Duration drainTimeout,
        Duration heartbeatInterval,
        Duration heartbeatTimeout,
        boolean reconnectEnabled,
        int maxReconnectAttempts,
        Duration initialReconnectBackoff,
        Duration maxReconnectBackoff,
        int maxReplayBufferBytes
) {

    public enum AuthMode {
        BEARER_HEADER,
        QUERY_PARAM
    }

    public AsrStreamClientConfig {
        Objects.requireNonNull(endpointUri, "endpointUri must not be null");
        authMode = authMode == null ? AuthMode.BEARER_HEADER : authMode;
        if (sampleRate < 8000 || sampleRate > 384000) {
            throw new IllegalArgumentException("sampleRate must be between 8000 and 384000");
        }
        Objects.requireNonNull(sampleFormat, "sampleFormat must not be null");
        Objects.requireNonNull(connectTimeout, "connectTimeout must not be null");
        Objects.requireNonNull(drainTimeout, "drainTimeout must not be null");
        Objects.requireNonNull(heartbeatInterval, "heartbeatInterval must not be null");
        Objects.requireNonNull(heartbeatTimeout, "heartbeatTimeout must not be null");
        if (maxReconnectAttempts < 0) {
            throw new IllegalArgumentException("maxReconnectAttempts must be >= 0");
        }
        Objects.requireNonNull(initialReconnectBackoff, "initialReconnectBackoff must not be null");
        Objects.requireNonNull(maxReconnectBackoff, "maxReconnectBackoff must not be null");
        if (maxReplayBufferBytes < 0) {
            throw new IllegalArgumentException("maxReplayBufferBytes must be >= 0");
        }
    }

    public boolean shouldSendConfigFrame() {
        if (alwaysSendConfigFrame) {
            return true;
        }
        StreamSampleFormat endpointDefault = compatEndpoint ? StreamSampleFormat.FLOAT32 : StreamSampleFormat.INT16;
        return sampleRate != 16000 || sampleFormat != endpointDefault;
    }

    public static Builder builder(URI endpointUri) {
        return new Builder(endpointUri);
    }

    public static final class Builder {
        private final URI endpointUri;
        private String authToken;
        private AuthMode authMode = AuthMode.BEARER_HEADER;
        private int sampleRate = 16000;
        private StreamSampleFormat sampleFormat;
        private Boolean compatEndpoint;
        private boolean alwaysSendConfigFrame = false;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration drainTimeout = Duration.ofSeconds(30);
        private Duration heartbeatInterval = Duration.ofSeconds(10);
        private Duration heartbeatTimeout = Duration.ofSeconds(30);
        private boolean reconnectEnabled = true;
        private int maxReconnectAttempts = 5;
        private Duration initialReconnectBackoff = Duration.ofMillis(150);
        private Duration maxReconnectBackoff = Duration.ofSeconds(3);
        private int maxReplayBufferBytes = 2 * 1024 * 1024;

        private Builder(URI endpointUri) {
            this.endpointUri = Objects.requireNonNull(endpointUri, "endpointUri must not be null");
        }

        public Builder authToken(String authToken) {
            this.authToken = authToken;
            return this;
        }

        public Builder authMode(AuthMode authMode) {
            this.authMode = Objects.requireNonNull(authMode);
            return this;
        }

        public Builder sampleRate(int sampleRate) {
            this.sampleRate = sampleRate;
            return this;
        }

        public Builder sampleFormat(StreamSampleFormat sampleFormat) {
            this.sampleFormat = Objects.requireNonNull(sampleFormat);
            return this;
        }

        public Builder compatEndpoint(boolean compatEndpoint) {
            this.compatEndpoint = compatEndpoint;
            return this;
        }

        public Builder alwaysSendConfigFrame(boolean alwaysSendConfigFrame) {
            this.alwaysSendConfigFrame = alwaysSendConfigFrame;
            return this;
        }

        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = Objects.requireNonNull(connectTimeout);
            return this;
        }

        public Builder drainTimeout(Duration drainTimeout) {
            this.drainTimeout = Objects.requireNonNull(drainTimeout);
            return this;
        }

        public Builder heartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = Objects.requireNonNull(heartbeatInterval);
            return this;
        }

        public Builder heartbeatTimeout(Duration heartbeatTimeout) {
            this.heartbeatTimeout = Objects.requireNonNull(heartbeatTimeout);
            return this;
        }

        public Builder reconnectEnabled(boolean reconnectEnabled) {
            this.reconnectEnabled = reconnectEnabled;
            return this;
        }

        public Builder maxReconnectAttempts(int maxReconnectAttempts) {
            this.maxReconnectAttempts = maxReconnectAttempts;
            return this;
        }

        public Builder initialReconnectBackoff(Duration initialReconnectBackoff) {
            this.initialReconnectBackoff = Objects.requireNonNull(initialReconnectBackoff);
            return this;
        }

        public Builder maxReconnectBackoff(Duration maxReconnectBackoff) {
            this.maxReconnectBackoff = Objects.requireNonNull(maxReconnectBackoff);
            return this;
        }

        public Builder maxReplayBufferBytes(int maxReplayBufferBytes) {
            this.maxReplayBufferBytes = maxReplayBufferBytes;
            return this;
        }

        public AsrStreamClientConfig build() {
            String path = endpointUri.getPath();
            boolean resolvedCompat = compatEndpoint != null
                    ? compatEndpoint
                    : (path == null || path.isEmpty() || "/".equals(path));
            StreamSampleFormat resolvedFormat = sampleFormat != null
                    ? sampleFormat
                    : (resolvedCompat ? StreamSampleFormat.FLOAT32 : StreamSampleFormat.INT16);
            return new AsrStreamClientConfig(
                    endpointUri,
                    authToken,
                    authMode,
                    sampleRate,
                    resolvedFormat,
                    resolvedCompat,
                    alwaysSendConfigFrame,
                    connectTimeout,
                    drainTimeout,
                    heartbeatInterval,
                    heartbeatTimeout,
                    reconnectEnabled,
                    maxReconnectAttempts,
                    initialReconnectBackoff,
                    maxReconnectBackoff,
                    maxReplayBufferBytes);
        }
    }
}
