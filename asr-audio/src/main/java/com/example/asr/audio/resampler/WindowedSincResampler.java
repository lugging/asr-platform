package com.example.asr.audio.resampler;

/**
 * Windowed-sinc (Blackman-windowed) band-limited resampler for clean ASR acoustic resampling
 * (e.g. 48kHz/44.1kHz/8kHz -> 16kHz) without aliasing distortion.
 */
public final class WindowedSincResampler {

    private static final int HALF_ZEROS = 16;

    private WindowedSincResampler() {}

    public static float[] resample(float[] input, int sourceRate, int targetRate) {
        if (sourceRate == targetRate || input.length == 0) {
            return input;
        }
        double ratio = (double) targetRate / (double) sourceRate;
        int outputLength = Math.max(1, (int) Math.round(input.length * ratio));
        float[] output = new float[outputLength];

        // Anti-aliasing cutoff when downsampling
        double cutoff = Math.min(1.0d, ratio) * 0.94d;
        double filterScale = cutoff;
        double support = HALF_ZEROS / cutoff;
        int radius = (int) Math.ceil(support);

        for (int i = 0; i < outputLength; i++) {
            double srcCenter = i / ratio;
            int left = Math.max(0, (int) Math.floor(srcCenter - support));
            int right = Math.min(input.length - 1, (int) Math.ceil(srcCenter + support));

            double sum = 0.0d;
            double weightSum = 0.0d;
            for (int j = left; j <= right && (j - left) <= (radius * 2 + 4); j++) {
                double dist = srcCenter - j;
                double x = dist * cutoff;
                if (Math.abs(dist) > support) {
                    continue;
                }
                double sinc = Math.abs(x) < 1e-9 ? 1.0d : Math.sin(Math.PI * x) / (Math.PI * x);
                double windowPos = (dist / support + 1.0d) * 0.5d; // [0, 1]
                double window = 0.42d
                        - 0.5d * Math.cos(2.0d * Math.PI * windowPos)
                        + 0.08d * Math.cos(4.0d * Math.PI * windowPos);
                double weight = sinc * window * filterScale;
                sum += input[j] * weight;
                weightSum += weight;
            }
            float value = weightSum > 1e-8 ? (float) (sum / weightSum) : 0.0f;
            output[i] = Math.max(-1.0f, Math.min(1.0f, value));
        }
        return output;
    }
}
