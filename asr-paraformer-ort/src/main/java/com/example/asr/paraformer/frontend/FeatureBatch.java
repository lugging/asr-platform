package com.example.asr.paraformer.frontend;

import java.nio.FloatBuffer;
import java.util.Objects;

public record FeatureBatch(
        FloatBuffer buffer,
        long[] shape,
        int[] lengths,
        int batchSize,
        int frameCount,
        int featureDim
) {
    public FeatureBatch {
        Objects.requireNonNull(buffer, "buffer must not be null");
        Objects.requireNonNull(shape, "shape must not be null");
        Objects.requireNonNull(lengths, "lengths must not be null");
    }

    public boolean isEmpty() {
        return frameCount <= 0 || lengths.length == 0 || lengths[0] <= 0;
    }

    public static FeatureBatch empty(int featureDim) {
        return new FeatureBatch(
                FloatBuffer.allocate(0),
                new long[]{1, 0, featureDim},
                new int[]{0},
                1,
                0,
                featureDim);
    }
}
