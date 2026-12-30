package com.example.asr.paraformer.frontend;

import com.example.asr.core.exception.FeatureExtractionException;
import com.example.asr.core.model.AudioData;
import java.nio.FloatBuffer;
import java.util.Objects;

/**
 * Complete offline Paraformer acoustic frontend:
 * AudioData -> Kaldi Fbank (80-dim) -> Offline LFR splicing (m=7, n=6 -> 560-dim) -> CMVN.
 */
public final class ParaformerFrontend {

    private final FrontendConfig config;
    private final KaldiFbankExtractor fbankExtractor;
    private final CmvnStats cmvnStats;

    public ParaformerFrontend(FrontendConfig config, CmvnStats cmvnStats) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.fbankExtractor = new KaldiFbankExtractor(config);
        this.cmvnStats = Objects.requireNonNull(cmvnStats, "cmvnStats must not be null");
    }

    public int outputFeatureDim() {
        return config.outputFeatureDim();
    }

    public FeatureBatch extract(AudioData audio) {
        Objects.requireNonNull(audio, "audio must not be null");
        if (audio.sampleRate() != config.sampleRate()) {
            throw new FeatureExtractionException("Expected audio sampleRate=" + config.sampleRate()
                    + ", but got " + audio.sampleRate());
        }
        if (audio.channels() != 1) {
            throw new FeatureExtractionException("Expected mono audio (channels=1), got " + audio.channels());
        }

        float[][] fbankFrames = fbankExtractor.extract(audio.samples());
        int fbankCount = fbankFrames.length;
        int outDim = config.outputFeatureDim();
        if (fbankCount == 0) {
            return FeatureBatch.empty(outDim);
        }

        int m = config.lfrM();
        int n = config.lfrN();
        int tLfr = (int) Math.ceil((double) fbankCount / n);
        int leftPadding = (m - 1) / 2;
        int paddedCount = fbankCount + leftPadding;
        int melDim = config.numMelBins();

        float[] lfrFeatures = new float[tLfr * outDim];

        for (int i = 0; i < tLfr; i++) {
            int outOffset = i * outDim;
            int startPaddedIdx = i * n;
            for (int k = 0; k < m; k++) {
                int paddedIdx = startPaddedIdx + k;
                int srcFrameIdx;
                if (paddedIdx < leftPadding) {
                    srcFrameIdx = 0; // Left pad by repeating fbank[0]
                } else if (paddedIdx >= paddedCount) {
                    srcFrameIdx = fbankCount - 1; // Right pad by repeating fbank[-1]
                } else {
                    srcFrameIdx = paddedIdx - leftPadding;
                }
                System.arraycopy(fbankFrames[srcFrameIdx], 0, lfrFeatures, outOffset + k * melDim, melDim);
            }
        }

        cmvnStats.applyInPlace(lfrFeatures, tLfr, outDim);

        return new FeatureBatch(
                FloatBuffer.wrap(lfrFeatures),
                new long[]{1L, tLfr, outDim},
                new int[]{tLfr},
                1,
                tLfr,
                outDim);
    }
}
