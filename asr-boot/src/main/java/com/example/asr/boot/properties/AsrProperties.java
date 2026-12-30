package com.example.asr.boot.properties;

import com.example.asr.core.enums.AudioFormat;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "asr")
public record AsrProperties(
        @NotNull @Valid Model model,
        @NotNull @Valid Runtime runtime,
        @NotNull @Valid Execution execution,
        @NotNull @Valid Audio audio,
        @NotNull @Valid WebSocket websocket
) {

    public AsrProperties {
        if (websocket == null) {
            websocket = WebSocket.defaults();
        }
    }

    public record Model(
            @NotBlank String name,
            @NotBlank String version,
            @NotNull Path directory,
            boolean warmupEnabled,
            boolean verifyChecksum,
            boolean failFastOnStartup
    ) {}

    public record Runtime(
            @NotBlank String provider,
            @Min(1) int intraOpThreads,
            @Min(1) int interOpThreads,
            @NotBlank String executionMode,
            @NotBlank String optimizationLevel
    ) {
        public boolean isParallelExecution() {
            return "PARALLEL".equalsIgnoreCase(executionMode.trim());
        }
    }

    public record Execution(
            @Min(1) int workers,
            @Min(1) int queueCapacity,
            @NotNull Duration queueTimeout,
            @NotNull Duration requestTimeout,
            @NotNull Duration drainTimeout
    ) {
        @AssertTrue(message = "asr.execution.queue-timeout must be strictly smaller than asr.execution.request-timeout")
        public boolean isQueueTimeoutValid() {
            return queueTimeout != null
                    && requestTimeout != null
                    && !queueTimeout.isNegative()
                    && !queueTimeout.isZero()
                    && queueTimeout.compareTo(requestTimeout) < 0;
        }
    }

    public record Audio(
            @Min(8000) int sampleRate,
            @Min(1) int channels,
            @NotNull Duration maxDuration,
            @NotNull DataSize maxUploadSize,
            @NotEmpty List<String> allowedFormats
    ) {
        public Set<AudioFormat> parsedAllowedFormats() {
            return allowedFormats.stream()
                    .map(AudioFormat::fromExtensionOrName)
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    public record WebSocket(
            @NotBlank String wsPath,
            @NotNull String compatPath,
            List<String> authTokens,
            @Min(1) int maxConnections,
            @Min(1024) int maxMessageSize,
            @Min(1) int maxQueueSize,
            @Min(1) int nnPoolSize,
            @NotNull Duration drainTimeout,
            @NotNull Duration readyGreetingDelay,
            @NotNull Duration serverPingInterval,
            @NotNull Duration idleTimeout,
            @NotNull @Valid Endpoint endpoint,
            @NotNull @Valid Punct punct,
            @NotNull @Valid Log log
    ) {
        public WebSocket {
            if (compatPath == null) {
                compatPath = "/";
            }
            if (authTokens == null) {
                authTokens = List.of();
            }
            if (endpoint == null) {
                endpoint = Endpoint.defaults();
            }
            if (punct == null) {
                punct = new Punct(false);
            }
            if (log == null) {
                log = new Log(true, false, true);
            }
        }

        public static WebSocket defaults() {
            return new WebSocket(
                    "/v1/asr/stream",
                    "/",
                    List.of(),
                    50,
                    1_048_576,
                    32,
                    1,
                    Duration.ofSeconds(60),
                    Duration.ofMillis(100),
                    Duration.ofSeconds(25),
                    Duration.ofSeconds(120),
                    Endpoint.defaults(),
                    new Punct(false),
                    new Log(true, false, true));
        }

        public record Endpoint(
                @DecimalMin("0.1") double rule1MinTrailingSilence,
                @DecimalMin("0.1") double rule2MinTrailingSilence,
                @DecimalMin("1.0") double rule3MinUtteranceLength,
                @DecimalMin("0.0") double tailPaddingSeconds,
                @DecimalMin("0.0001") double silenceRmsThreshold,
                @DecimalMin("0.05") double partialIntervalSeconds
        ) {
            public static Endpoint defaults() {
                return new Endpoint(2.4d, 1.2d, 20.0d, 0.3d, 0.008d, 0.25d);
            }
        }

        public record Punct(boolean enabled) {}

        public record Log(
                boolean recognitionResults,
                boolean audioFrames,
                boolean perConnectionStats
        ) {}
    }
}
