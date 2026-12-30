package com.example.asr.application.stream;

import java.util.List;

/**
 * Immutable snapshots matching API.md section 9 (`/health`, `/status`, `/stats`).
 */
public final class StreamingStatsSnapshot {

    private StreamingStatsSnapshot() {}

    public record ConnectionCounts(
            long total,
            long active,
            long rejectedFull,
            long rejectedAuth
    ) {}

    public record ErrorCounts(
            long protocol,
            long decode
    ) {}

    public record WorkerSnapshot(
            int index,
            int sessions,
            double audioSeconds,
            double decodeSeconds,
            Double rtf
    ) {}

    public record StatsReport(
            double uptimeSeconds,
            ConnectionCounts connections,
            ErrorCounts errors,
            long messagesSent,
            long batches,
            double audioSeconds,
            double decodeSeconds,
            Double rtf,
            List<WorkerSnapshot> workers,
            int maxConnections
    ) {}
}
