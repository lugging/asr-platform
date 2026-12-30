package com.example.asr.paraformer.runtime;

public record OnnxRuntimeConfig(
        String provider,
        int intraOpThreads,
        int interOpThreads,
        boolean parallelExecution,
        String optimizationLevel
) {
    public static OnnxRuntimeConfig defaultCpu() {
        return new OnnxRuntimeConfig("CPU", 2, 1, false, "ALL_OPT");
    }
}
