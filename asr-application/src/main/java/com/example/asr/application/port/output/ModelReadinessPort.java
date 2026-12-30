package com.example.asr.application.port.output;

import com.example.asr.core.enums.ModelLifecycleState;

public interface ModelReadinessPort {

    ModelLifecycleState currentState();

    default boolean isReady() {
        return currentState().isReadyForTraffic();
    }

    String failureReason();
}
