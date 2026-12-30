package com.example.asr.client;

import com.example.asr.core.stream.StreamEvent;

/**
 * Callback interface for streaming WebSocket events, keepalive and reconnection lifecycle.
 */
public interface AsrStreamClientListener {

    default void onReady(StreamEvent ready) {}

    default void onPartial(StreamEvent partial) {}

    default void onFinal(StreamEvent finalSegment) {}

    default void onComplete(StreamEvent complete) {}

    default void onCompatDone() {}

    default void onError(StreamEvent error) {}

    default void onReconnecting(int attempt, long delayMillis, Throwable cause) {}

    default void onReconnected(int attempt) {}

    default void onClosed(int statusCode, String reason) {}

    static AsrStreamClientListener noop() {
        return new AsrStreamClientListener() {};
    }
}
