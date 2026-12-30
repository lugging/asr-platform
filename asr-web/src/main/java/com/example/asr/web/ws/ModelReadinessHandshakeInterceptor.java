package com.example.asr.web.ws;

import com.example.asr.application.port.input.StreamingAsrUseCase;
import com.example.asr.core.enums.ModelLifecycleState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * Rejects WebSocket HTTP Upgrade requests with HTTP 503 when the model is still loading
 * or in error/draining state (API.md section 1: "WebSocket 握手会被拒绝并返回 HTTP 503").
 */
public final class ModelReadinessHandshakeInterceptor implements HandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger("asr.ws");

    private final StreamingAsrUseCase streamingUseCase;
    private final ObjectMapper mapper;

    public ModelReadinessHandshakeInterceptor(StreamingAsrUseCase streamingUseCase, ObjectMapper mapper) {
        this.streamingUseCase = Objects.requireNonNull(streamingUseCase, "streamingUseCase must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes) throws IOException {
        if (streamingUseCase.isModelReady()) {
            return true;
        }
        ModelLifecycleState state = streamingUseCase.lifecycleState();
        String statusStr = state == ModelLifecycleState.FAILED ? "error" : "starting";

        log.warn("Rejecting WebSocket handshake on {} with HTTP 503: model state={}",
                request.getURI().getPath(), state);

        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        ObjectNode denial = mapper.createObjectNode();
        denial.put("status", statusStr);
        denial.put("error", "service_unavailable");
        denial.put("message", "the model is still loading, retry later");
        byte[] bytes = mapper.writeValueAsString(denial).getBytes(StandardCharsets.UTF_8);
        response.getBody().write(bytes);
        response.flush();
        return false;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception) {
        // No-op
    }
}
