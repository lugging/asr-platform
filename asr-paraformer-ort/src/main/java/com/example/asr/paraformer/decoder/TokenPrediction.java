package com.example.asr.paraformer.decoder;

import java.util.Arrays;

public record TokenPrediction(
        int[] tokenIds,
        int validTokenCount
) {
    public TokenPrediction {
        tokenIds = tokenIds == null ? new int[0] : Arrays.copyOf(tokenIds, tokenIds.length);
    }

    public static TokenPrediction empty() {
        return new TokenPrediction(new int[0], 0);
    }
}
