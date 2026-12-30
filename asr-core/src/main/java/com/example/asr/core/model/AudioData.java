package com.example.asr.core.model;

import java.util.Arrays;
import java.util.Objects;

/**
 * Normalized PCM floating-point audio carrier in [-1.0, 1.0].
 * Ownership note: the float[] buffer is owned by the recognition pipeline for a single request
 * and must not be mutated concurrently after construction.
 */
public record AudioData(
        float[] samples,
        int sampleRate,
        int channels
) {
    public AudioData {
        Objects.requireNonNull(samples, "samples must not be null");
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive, got: " + sampleRate);
        }
        if (channels <= 0) {
            throw new IllegalArgumentException("channels must be positive, got: " + channels);
        }
        if (samples.length % channels != 0) {
            throw new IllegalArgumentException("samples.length must be divisible by channels");
        }
    }

    public static AudioData copyOf(float[] samples, int sampleRate, int channels) {
        Objects.requireNonNull(samples, "samples must not be null");
        return new AudioData(Arrays.copyOf(samples, samples.length), sampleRate, channels);
    }

    public int frameCount() {
        return samples.length / channels;
    }

    public boolean isEmpty() {
        return samples.length == 0;
    }

    public double durationSeconds() {
        return (double) samples.length / sampleRate / channels;
    }

    public long durationMillis() {
        return Math.round(durationSeconds() * 1000.0d);
    }
}
