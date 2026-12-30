package com.example.asr.application.stream;

import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamSampleFormat;

/**
 * Handle to one live WebSocket streaming recognition session.
 */
public interface StreamingSessionHandle extends AutoCloseable {

    String sessionId();

    int sampleRate();

    StreamSampleFormat sampleFormat();

    int currentSegment();

    long framesReceived();

    double receivedAudioSeconds();

    /**
     * Updates audio input parameters before the first audio chunk has been submitted.
     */
    void reconfigureBeforeAudio(int sampleRate, StreamSampleFormat sampleFormat);

    /**
     * Submits a binary PCM chunk with bounded-queue backpressure.
     */
    void submitAudio(byte[] pcmBytes);

    /**
     * Signals `Done` from client, flushes tail silence and triggers `final` + `complete`.
     */
    void submitEnd();

    /**
     * Immediately aborts and detaches the session (client disconnect, timeout or protocol error).
     */
    @Override
    void close();

    interface Listener {
        void onEvent(StreamEvent event);

        void onStreamCompleted();

        void onStreamFailed(String wireErrorCode, int closeCode, String message);
    }
}
