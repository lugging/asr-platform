package com.example.asr.application.stream;

import com.example.asr.application.stream.StreamingStatsSnapshot.ConnectionCounts;
import com.example.asr.application.stream.StreamingStatsSnapshot.ErrorCounts;
import com.example.asr.application.stream.StreamingStatsSnapshot.StatsReport;
import com.example.asr.application.stream.StreamingStatsSnapshot.WorkerSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe connection, concurrency quota, error, worker load and RTF statistics tracker
 * conforming to API.md sections 2, 9 and 10.
 */
public final class StreamingStatsRegistry {

    private final long startedAtNanos = System.nanoTime();
    private final int maxConnections;
    private final WorkerSlot[] workerSlots;

    private long totalConnections;
    private long activeConnections;
    private long rejectedFull;
    private long rejectedAuth;

    private final LongAdder protocolErrors = new LongAdder();
    private final LongAdder decodeErrors = new LongAdder();
    private final LongAdder messagesSent = new LongAdder();
    private final LongAdder batches = new LongAdder();

    public StreamingStatsRegistry(int maxConnections, int workerCount) {
        if (maxConnections < 1) {
            throw new IllegalArgumentException("maxConnections must be >= 1");
        }
        if (workerCount < 1) {
            throw new IllegalArgumentException("workerCount must be >= 1");
        }
        this.maxConnections = maxConnections;
        this.workerSlots = new WorkerSlot[workerCount];
        for (int i = 0; i < workerCount; i++) {
            this.workerSlots[i] = new WorkerSlot(i);
        }
    }

    public int maxConnections() {
        return maxConnections;
    }

    public int workerCount() {
        return workerSlots.length;
    }

    public synchronized boolean tryAcquireConnection() {
        if (activeConnections >= maxConnections) {
            rejectedFull++;
            return false;
        }
        activeConnections++;
        totalConnections++;
        return true;
    }

    public synchronized void releaseConnection() {
        if (activeConnections > 0) {
            activeConnections--;
        }
    }

    public synchronized void recordUnauthorized() {
        rejectedAuth++;
    }

    public void recordProtocolError() {
        protocolErrors.increment();
    }

    public void recordDecodeError() {
        decodeErrors.increment();
    }

    public void recordMessageSent() {
        messagesSent.increment();
    }

    public int acquireLeastLoadedWorker() {
        int bestIdx = 0;
        int bestCount = Integer.MAX_VALUE;
        for (WorkerSlot slot : workerSlots) {
            int cur = slot.activeSessions.get();
            if (cur < bestCount) {
                bestCount = cur;
                bestIdx = slot.index;
            }
        }
        workerSlots[bestIdx].activeSessions.incrementAndGet();
        return bestIdx;
    }

    public void releaseWorker(int workerIndex) {
        if (workerIndex >= 0 && workerIndex < workerSlots.length) {
            workerSlots[workerIndex].activeSessions.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    public void recordDecodeStep(int workerIndex, double stepAudioSeconds, double stepDecodeSeconds) {
        batches.increment();
        if (workerIndex >= 0 && workerIndex < workerSlots.length) {
            workerSlots[workerIndex].addStep(stepAudioSeconds, stepDecodeSeconds);
        }
    }

    public double uptimeSeconds() {
        double sec = (System.nanoTime() - startedAtNanos) / 1_000_000_000.0d;
        return Math.round(sec * 10.0d) / 10.0d;
    }

    public synchronized ConnectionCounts connectionCounts() {
        return new ConnectionCounts(totalConnections, activeConnections, rejectedFull, rejectedAuth);
    }

    public List<WorkerSnapshot> workerSnapshots() {
        List<WorkerSnapshot> list = new ArrayList<>(workerSlots.length);
        for (WorkerSlot slot : workerSlots) {
            list.add(slot.snapshot());
        }
        return List.copyOf(list);
    }

    public StatsReport snapshot() {
        List<WorkerSnapshot> workers = workerSnapshots();
        double totalAudio = 0.0d;
        double totalDecode = 0.0d;
        for (WorkerSnapshot w : workers) {
            totalAudio += w.audioSeconds();
            totalDecode += w.decodeSeconds();
        }
        double roundedAudio = round2(totalAudio);
        double roundedDecode = round2(totalDecode);
        Double rtf = totalAudio > 0.0d ? round4(totalDecode / totalAudio) : null;
        return new StatsReport(
                uptimeSeconds(),
                connectionCounts(),
                new ErrorCounts(protocolErrors.sum(), decodeErrors.sum()),
                messagesSent.sum(),
                batches.sum(),
                roundedAudio,
                roundedDecode,
                rtf,
                workers,
                maxConnections);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    private static final class WorkerSlot {
        private final int index;
        private final AtomicInteger activeSessions = new AtomicInteger(0);
        private double audioSeconds;
        private double decodeSeconds;

        private WorkerSlot(int index) {
            this.index = index;
        }

        synchronized void addStep(double audioSec, double decodeSec) {
            if (audioSec > 0.0d) {
                this.audioSeconds += audioSec;
            }
            if (decodeSec > 0.0d) {
                this.decodeSeconds += decodeSec;
            }
        }

        synchronized WorkerSnapshot snapshot() {
            double a = round2(audioSeconds);
            double d = round2(decodeSeconds);
            Double rtf = audioSeconds > 0.0d ? round4(decodeSeconds / audioSeconds) : null;
            return new WorkerSnapshot(index, activeSessions.get(), a, d, rtf);
        }
    }
}
