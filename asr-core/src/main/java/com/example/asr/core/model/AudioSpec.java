package com.example.asr.core.model;

import com.example.asr.core.enums.AudioFormat;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

public record AudioSpec(
        int targetSampleRate,
        int targetChannels,
        Duration maxDuration,
        Set<AudioFormat> allowedFormats
) {
    public AudioSpec {
        if (targetSampleRate <= 0) {
            throw new IllegalArgumentException("targetSampleRate must be positive");
        }
        if (targetChannels != 1) {
            throw new IllegalArgumentException("ASR baseline requires mono targetChannels=1");
        }
        Objects.requireNonNull(maxDuration, "maxDuration must not be null");
        if (maxDuration.isZero() || maxDuration.isNegative()) {
            throw new IllegalArgumentException("maxDuration must be positive");
        }
        Objects.requireNonNull(allowedFormats, "allowedFormats must not be null");
        if (allowedFormats.isEmpty()) {
            throw new IllegalArgumentException("allowedFormats must not be empty");
        }
        allowedFormats = Set.copyOf(allowedFormats);
    }

    public long maxFrameCountForRate(int sourceSampleRate) {
        long millis = maxDuration.toMillis();
        return Math.multiplyExact((long) sourceSampleRate, millis) / 1000L;
    }
}
