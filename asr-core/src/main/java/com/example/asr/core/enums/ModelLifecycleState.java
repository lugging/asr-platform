package com.example.asr.core.enums;

public enum ModelLifecycleState {
    NEW(false),
    LOADING(false),
    VALIDATING(false),
    WARMING_UP(false),
    READY(true),
    DRAINING(false),
    CLOSED(false),
    FAILED(false);

    private final boolean readyForTraffic;

    ModelLifecycleState(boolean readyForTraffic) {
        this.readyForTraffic = readyForTraffic;
    }

    public boolean isReadyForTraffic() {
        return readyForTraffic;
    }
}
