package com.example.asr.boot.config;

import com.example.asr.application.port.input.StreamingAsrUseCase;
import com.example.asr.application.port.output.StreamPcmChunkizer;
import com.example.asr.application.stream.StreamingAsrService;
import com.example.asr.application.stream.StreamingStatsRegistry;
import com.example.asr.audio.stream.StreamingPcmChunkizerAdapter;
import com.example.asr.boot.lifecycle.ManagedModelLifecycle;
import com.example.asr.boot.metrics.MicrometerAsrMetricsRecorder;
import com.example.asr.boot.properties.AsrProperties;
import com.example.asr.core.stream.StreamEndpointConfig;
import com.example.asr.web.ws.AsrStreamWebSocketHandler;
import com.example.asr.web.ws.ModelReadinessHandshakeInterceptor;
import com.example.asr.web.ws.StreamMessageCodec;
import com.example.asr.web.ws.WebSocketProtocolSettings;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.lang.Nullable;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Wires WebSocket streaming ASR endpoints (`/v1/asr/stream` and optional `/`),
 * readiness handshake interceptor, session engine and container frame limits.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class AsrWebSocketConfiguration {

    @Bean
    public StreamPcmChunkizer streamPcmChunkizer() {
        return new StreamingPcmChunkizerAdapter();
    }

    @Bean
    public StreamingStatsRegistry streamingStatsRegistry(AsrProperties properties) {
        return new StreamingStatsRegistry(
                properties.websocket().maxConnections(),
                properties.websocket().nnPoolSize());
    }

    @Bean(destroyMethod = "close")
    public StreamingAsrService streamingAsrService(
            ManagedModelLifecycle managedModelLifecycle,
            StreamPcmChunkizer streamPcmChunkizer,
            StreamingStatsRegistry statsRegistry,
            AsrProperties properties,
            MicrometerAsrMetricsRecorder metricsRecorder) {
        AsrProperties.WebSocket ws = properties.websocket();
        AsrProperties.WebSocket.Endpoint ep = ws.endpoint();
        StreamEndpointConfig endpointConfig = new StreamEndpointConfig(
                ep.rule1MinTrailingSilence(),
                ep.rule2MinTrailingSilence(),
                ep.rule3MinUtteranceLength(),
                ep.tailPaddingSeconds(),
                ep.silenceRmsThreshold(),
                ep.partialIntervalSeconds(),
                ws.punct().enabled());

        return new StreamingAsrService(
                managedModelLifecycle,
                managedModelLifecycle,
                streamPcmChunkizer,
                statsRegistry,
                endpointConfig,
                ws.maxQueueSize(),
                properties.execution().requestTimeout(),
                ws.log().recognitionResults(),
                ws.log().audioFrames(),
                ws.log().perConnectionStats(),
                metricsRecorder);
    }

    @Bean
    public WebSocketProtocolSettings webSocketProtocolSettings(
            AsrProperties properties,
            Environment environment) {
        AsrProperties.WebSocket ws = properties.websocket();
        String envTokens = environment.getProperty("ASR_AUTH_TOKENS");
        List<String> resolvedTokens = (envTokens != null && !envTokens.isBlank())
                ? Arrays.stream(envTokens.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toList()
                : ws.authTokens();

        return new WebSocketProtocolSettings(
                ws.wsPath(),
                ws.compatPath(),
                resolvedTokens,
                ws.maxConnections(),
                ws.maxMessageSize(),
                ws.drainTimeout(),
                ws.readyGreetingDelay(),
                ws.serverPingInterval(),
                ws.idleTimeout(),
                properties.model().version(),
                properties.model().directory().toString(),
                properties.runtime().intraOpThreads(),
                false);
    }

    @Bean
    public StreamMessageCodec streamMessageCodec(ObjectMapper objectMapper) {
        return new StreamMessageCodec(objectMapper);
    }

    @Bean
    public AsrStreamWebSocketHandler asrStreamWebSocketHandler(
            StreamingAsrUseCase streamingAsrUseCase,
            StreamMessageCodec streamMessageCodec,
            WebSocketProtocolSettings settings) {
        return new AsrStreamWebSocketHandler(streamingAsrUseCase, streamMessageCodec, settings);
    }

    @Bean
    public ModelReadinessHandshakeInterceptor modelReadinessHandshakeInterceptor(
            StreamingAsrUseCase streamingAsrUseCase,
            ObjectMapper objectMapper) {
        return new ModelReadinessHandshakeInterceptor(streamingAsrUseCase, objectMapper);
    }

    @Bean
    public WebSocketConfigurer asrWebSocketConfigurer(
            AsrStreamWebSocketHandler handler,
            ModelReadinessHandshakeInterceptor readinessInterceptor,
            WebSocketProtocolSettings settings) {
        return (WebSocketHandlerRegistry registry) -> {
            String[] paths = settings.isCompatEnabled()
                    ? new String[]{settings.wsPath(), settings.compatPath()}
                    : new String[]{settings.wsPath()};
            registry.addHandler(handler, paths)
                    .addInterceptors(readinessInterceptor)
                    .setAllowedOriginPatterns("*");
        };
    }

    @Bean
    public SmartInitializingSingleton jakartaWebSocketContainerCustomizer(
            @Nullable ServletContext servletContext,
            WebSocketProtocolSettings settings) {
        return () -> {
            if (servletContext == null) {
                return;
            }
            Object attr = servletContext.getAttribute(ServerContainer.class.getName());
            if (attr instanceof ServerContainer container) {
                // Allow container fragment delivery while AsrStreamWebSocketHandler enforces exact maxMessageSize -> 1009
                container.setDefaultMaxBinaryMessageBufferSize(settings.maxMessageSize());
                container.setDefaultMaxTextMessageBufferSize(settings.maxMessageSize());
                long idleMs = settings.idleTimeout().toMillis();
                if (idleMs > 0L) {
                    container.setDefaultMaxSessionIdleTimeout(idleMs);
                }
            }
        };
    }
}
