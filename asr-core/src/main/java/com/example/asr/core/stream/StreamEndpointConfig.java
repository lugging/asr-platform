package com.example.asr.core.stream;

/**
 * Silence endpoint segmentation rules and tail silence padding defined in API.md section 6.
 */
public record StreamEndpointConfig(
        double rule1MinTrailingSilenceSeconds,
        double rule2MinTrailingSilenceSeconds,
        double rule3MinUtteranceLengthSeconds,
        double tailPaddingSeconds,
        double silenceRmsThreshold,
        double partialIntervalSeconds,
        boolean punctuationEnabled
) {

    public StreamEndpointConfig {
        if (rule1MinTrailingSilenceSeconds <= 0.0 || !Double.isFinite(rule1MinTrailingSilenceSeconds)) {
            throw new IllegalArgumentException("rule1MinTrailingSilenceSeconds must be > 0");
        }
        if (rule2MinTrailingSilenceSeconds <= 0.0 || !Double.isFinite(rule2MinTrailingSilenceSeconds)) {
            throw new IllegalArgumentException("rule2MinTrailingSilenceSeconds must be > 0");
        }
        if (rule3MinUtteranceLengthSeconds <= 0.0 || !Double.isFinite(rule3MinUtteranceLengthSeconds)) {
            throw new IllegalArgumentException("rule3MinUtteranceLengthSeconds must be > 0");
        }
        if (tailPaddingSeconds < 0.0 || !Double.isFinite(tailPaddingSeconds)) {
            throw new IllegalArgumentException("tailPaddingSeconds must be >= 0");
        }
        if (silenceRmsThreshold <= 0.0 || !Double.isFinite(silenceRmsThreshold)) {
            throw new IllegalArgumentException("silenceRmsThreshold must be > 0");
        }
        if (partialIntervalSeconds <= 0.0 || !Double.isFinite(partialIntervalSeconds)) {
            throw new IllegalArgumentException("partialIntervalSeconds must be > 0");
        }
    }

    public static StreamEndpointConfig defaults() {
        return new StreamEndpointConfig(2.4d, 1.2d, 20.0d, 0.3d, 0.008d, 0.25d, false);
    }
}
