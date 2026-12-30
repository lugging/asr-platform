package com.example.asr.web.ws;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * WebSocket transport and protocol configuration bound from `asr.websocket.*` without
 * introducing compile-time dependency on `asr-boot` properties.
 */
public record WebSocketProtocolSettings(
        String wsPath,
        String compatPath,
        List<String> authTokens,
        int maxConnections,
        int maxMessageSize,
        Duration drainTimeout,
        Duration readyGreetingDelay,
        Duration serverPingInterval,
        Duration idleTimeout,
        String serviceVersion,
        String modelDir,
        int modelThreads,
        boolean hotwordsEnabled
) {

    public WebSocketProtocolSettings {
        Objects.requireNonNull(wsPath, "wsPath must not be null");
        if (wsPath.isBlank()) {
            throw new IllegalArgumentException("wsPath must not be blank");
        }
        compatPath = compatPath == null ? "" : compatPath.trim();
        authTokens = authTokens == null
                ? List.of()
                : authTokens.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (maxConnections < 1) {
            throw new IllegalArgumentException("maxConnections must be >= 1");
        }
        if (maxMessageSize < 1024) {
            throw new IllegalArgumentException("maxMessageSize must be >= 1024");
        }
        Objects.requireNonNull(drainTimeout, "drainTimeout must not be null");
        Objects.requireNonNull(readyGreetingDelay, "readyGreetingDelay must not be null");
        Objects.requireNonNull(serverPingInterval, "serverPingInterval must not be null");
        Objects.requireNonNull(idleTimeout, "idleTimeout must not be null");
        serviceVersion = serviceVersion == null ? "0.1.0" : serviceVersion;
        modelDir = modelDir == null ? "" : modelDir;
    }

    public boolean isCompatEnabled() {
        return !compatPath.isEmpty() && !compatPath.equals(wsPath);
    }
}
