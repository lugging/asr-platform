package com.example.asr.application.port.input;

import com.example.asr.application.stream.StreamingSessionHandle;
import com.example.asr.application.stream.StreamingStatsSnapshot.ConnectionCounts;
import com.example.asr.application.stream.StreamingStatsSnapshot.StatsReport;
import com.example.asr.application.stream.StreamingStatsSnapshot.WorkerSnapshot;
import com.example.asr.core.enums.ModelLifecycleState;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.stream.StreamSampleFormat;
import java.util.List;

/**
 * Input port for streaming WebSocket sessions and companion `/health`, `/status`, `/stats` queries.
 */
public interface StreamingAsrUseCase {

    boolean isModelReady();

    ModelLifecycleState lifecycleState();

    String failureReason();

    ModelDescriptor modelDescriptor();

    boolean isPunctuationEnabled();

    int workerCount();

    int maxConnections();

    double uptimeSeconds();

    ConnectionCounts connectionCounts();

    List<WorkerSnapshot> workerSnapshots();

    StatsReport statsReport();

    void recordUnauthorizedConnection();

    void recordProtocolError();

    void recordDecodeError();

    void recordMessageSent();

    boolean tryAcquireConnectionSlot();

    void releaseConnectionSlot();

    void validateAudioFrameOnArrival(byte[] data, StreamSampleFormat format);

    StreamingSessionHandle openSession(
            String sessionId,
            int initialSampleRate,
            StreamSampleFormat initialFormat,
            StreamingSessionHandle.Listener listener);
}
