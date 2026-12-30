package com.example.asr.paraformer.frontend;

public record FrontendConfig(
        int sampleRate,
        int numMelBins,
        float frameLengthMs,
        float frameShiftMs,
        float preemphasis,
        String windowType,
        int lfrM,
        int lfrN
) {
    public static FrontendConfig defaultParaformer16k() {
        return new FrontendConfig(16000, 80, 25.0f, 10.0f, 0.97f, "hamming", 7, 6);
    }

    public int outputFeatureDim() {
        return numMelBins * lfrM;
    }

    public FrontendConfig withLfr(int lfrM, int lfrN) {
        return new FrontendConfig(
                sampleRate,
                numMelBins,
                frameLengthMs,
                frameShiftMs,
                preemphasis,
                windowType,
                lfrM,
                lfrN);
    }
}
