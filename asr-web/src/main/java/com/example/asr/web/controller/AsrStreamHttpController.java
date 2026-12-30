package com.example.asr.web.controller;

import com.example.asr.application.port.input.StreamingAsrUseCase;
import com.example.asr.application.stream.StreamingStatsSnapshot.ConnectionCounts;
import com.example.asr.application.stream.StreamingStatsSnapshot.StatsReport;
import com.example.asr.application.stream.StreamingStatsSnapshot.WorkerSnapshot;
import com.example.asr.core.enums.ModelLifecycleState;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.web.ws.WebSocketProtocolSettings;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Companion HTTP endpoints (`/health`, `/status`, `/stats`) specified in API.md sections 1 & 9.
 */
@RestController
public class AsrStreamHttpController {

    private final StreamingAsrUseCase streamingUseCase;
    private final WebSocketProtocolSettings settings;

    public AsrStreamHttpController(
            StreamingAsrUseCase streamingUseCase,
            WebSocketProtocolSettings settings) {
        this.streamingUseCase = Objects.requireNonNull(streamingUseCase, "streamingUseCase must not be null");
        this.settings = Objects.requireNonNull(settings, "settings must not be null");
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HealthBody(
            String status,
            @JsonProperty("active_connections") long activeConnections,
            String detail
    ) {}

    public record NotReadyBody(String status, String detail) {}

    public record ModelInfoBody(
            String dir,
            String type,
            @JsonProperty("decoding_method") String decodingMethod,
            @JsonProperty("sample_rate") int sampleRate,
            @JsonProperty("num_threads") int numThreads,
            boolean hotwords
    ) {}

    public record PunctBody(boolean enabled) {}

    public record ConcurrencyBody(
            int workers,
            @JsonProperty("max_connections") int maxConnections
    ) {}

    public record ConnectionsBody(
            long total,
            long active,
            @JsonProperty("rejected_full") long rejectedFull,
            @JsonProperty("rejected_auth") long rejectedAuth
    ) {
        static ConnectionsBody from(ConnectionCounts c) {
            return new ConnectionsBody(c.total(), c.active(), c.rejectedFull(), c.rejectedAuth());
        }

        static ConnectionsBody zeros() {
            return new ConnectionsBody(0L, 0L, 0L, 0L);
        }
    }

    public record WorkerBody(
            int index,
            int sessions,
            @JsonProperty("audio_seconds") double audioSeconds,
            @JsonProperty("decode_seconds") double decodeSeconds,
            Double rtf
    ) {
        static WorkerBody from(WorkerSnapshot w) {
            return new WorkerBody(w.index(), w.sessions(), w.audioSeconds(), w.decodeSeconds(), w.rtf());
        }
    }

    public record ErrorsBody(long protocol, long decode) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StatusBody(
            String status,
            boolean ready,
            String version,
            @JsonProperty("uptime_seconds") double uptimeSeconds,
            @JsonProperty("python_version") String pythonVersion,
            @JsonProperty("sherpa_onnx_version") String sherpaOnnxVersion,
            ModelInfoBody model,
            PunctBody punct,
            ConcurrencyBody concurrency,
            List<WorkerBody> workers,
            ConnectionsBody connections,
            String error
    ) {}

    public record StatsBody(
            @JsonProperty("uptime_seconds") double uptimeSeconds,
            ConnectionsBody connections,
            ErrorsBody errors,
            @JsonProperty("messages_sent") long messagesSent,
            long batches,
            @JsonProperty("audio_seconds") double audioSeconds,
            @JsonProperty("decode_seconds") double decodeSeconds,
            Double rtf,
            List<WorkerBody> workers,
            @JsonProperty("max_connections") int maxConnections
    ) {}

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<HealthBody> health() {
        if (streamingUseCase.isModelReady()) {
            long active = streamingUseCase.connectionCounts().active();
            return ResponseEntity.ok(new HealthBody("ok", active, null));
        }
        String status = mapStatusName(streamingUseCase.lifecycleState());
        String detail = "error".equals(status) ? streamingUseCase.failureReason() : null;
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new HealthBody(status, 0L, detail));
    }

    @GetMapping(value = "/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<StatusBody> status() {
        boolean ready = streamingUseCase.isModelReady();
        String status = ready ? "ready" : mapStatusName(streamingUseCase.lifecycleState());
        ModelDescriptor descriptor = streamingUseCase.modelDescriptor();

        ModelInfoBody model = new ModelInfoBody(
                settings.modelDir(),
                descriptor.name(),
                "greedy_search",
                descriptor.sampleRate(),
                settings.modelThreads(),
                settings.hotwordsEnabled());

        List<WorkerBody> workers = ready
                ? streamingUseCase.workerSnapshots().stream().map(WorkerBody::from).toList()
                : List.of();
        ConnectionsBody connections = ready
                ? ConnectionsBody.from(streamingUseCase.connectionCounts())
                : ConnectionsBody.zeros();
        String error = "error".equals(status) ? streamingUseCase.failureReason() : null;

        StatusBody body = new StatusBody(
                status,
                ready,
                settings.serviceVersion(),
                streamingUseCase.uptimeSeconds(),
                "JDK " + Runtime.version().feature(),
                "onnxruntime-1.21.0",
                model,
                new PunctBody(streamingUseCase.isPunctuationEnabled()),
                new ConcurrencyBody(streamingUseCase.workerCount(), streamingUseCase.maxConnections()),
                workers,
                connections,
                error);
        return ResponseEntity.ok(body);
    }

    @GetMapping(value = "/stats", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> stats() {
        if (!streamingUseCase.isModelReady()) {
            String status = mapStatusName(streamingUseCase.lifecycleState());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new NotReadyBody(status, "service is not ready"));
        }
        StatsReport report = streamingUseCase.statsReport();
        StatsBody body = new StatsBody(
                report.uptimeSeconds(),
                ConnectionsBody.from(report.connections()),
                new ErrorsBody(report.errors().protocol(), report.errors().decode()),
                report.messagesSent(),
                report.batches(),
                report.audioSeconds(),
                report.decodeSeconds(),
                report.rtf(),
                report.workers().stream().map(WorkerBody::from).toList(),
                report.maxConnections());
        return ResponseEntity.ok(body);
    }

    private static String mapStatusName(ModelLifecycleState state) {
        if (state == ModelLifecycleState.READY) {
            return "ready";
        }
        if (state == ModelLifecycleState.FAILED) {
            return "error";
        }
        return "starting";
    }
}
