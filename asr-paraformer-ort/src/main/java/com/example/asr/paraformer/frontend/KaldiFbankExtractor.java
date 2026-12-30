package com.example.asr.paraformer.frontend;

import com.example.asr.core.exception.FeatureExtractionException;

/**
 * Pure Java Kaldi-compatible Fbank extractor aligned with FunASR WavFrontend:
 * - Waveform scaled by 32768 (1 << 15)
 * - snip_edges = true
 * - DC offset removal per frame
 * - Pre-emphasis (0.97)
 * - Hamming / Povey window
 * - Power spectrum via radix-2 Cooley-Tukey FFT
 * - Kaldi Mel filterbank [20 Hz, Nyquist] with log energy floor FLT_EPSILON
 */
public final class KaldiFbankExtractor {

    private static final float WAVEFORM_SCALE = 32768.0f;
    private static final float ENERGY_FLOOR = 1.1920929e-7f;
    private static final float LOW_FREQ = 20.0f;

    private final int sampleRate;
    private final int numMelBins;
    private final int frameLengthSamples;
    private final int frameShiftSamples;
    private final int fftSize;
    private final float preemphasis;
    private final float[] window;
    private final int[] melBinStart;
    private final float[][] melWeights;

    public KaldiFbankExtractor(FrontendConfig config) {
        this.sampleRate = config.sampleRate();
        this.numMelBins = config.numMelBins();
        this.frameLengthSamples = Math.round(config.sampleRate() * config.frameLengthMs() / 1000.0f);
        this.frameShiftSamples = Math.round(config.sampleRate() * config.frameShiftMs() / 1000.0f);
        if (frameLengthSamples <= 0 || frameShiftSamples <= 0 || numMelBins <= 0) {
            throw new IllegalArgumentException("Invalid Fbank configuration: " + config);
        }
        this.fftSize = nextPowerOfTwo(frameLengthSamples);
        this.preemphasis = config.preemphasis();
        this.window = buildWindow(config.windowType(), frameLengthSamples);

        int numFftBins = fftSize / 2;
        this.melBinStart = new int[numMelBins];
        this.melWeights = new float[numMelBins][];
        buildMelFilterBank(sampleRate, fftSize, numFftBins, numMelBins);
    }

    public int numMelBins() {
        return numMelBins;
    }

    /**
     * Extracts [numFrames][numMelBins] flattened row-major float array.
     */
    public float[][] extract(float[] normalizedSamples) {
        if (normalizedSamples == null || normalizedSamples.length < frameLengthSamples) {
            return new float[0][numMelBins];
        }
        int numFrames = 1 + (normalizedSamples.length - frameLengthSamples) / frameShiftSamples;
        float[][] frames = new float[numFrames][numMelBins];

        float[] frameBuf = new float[frameLengthSamples];
        double[] real = new double[fftSize];
        double[] imag = new double[fftSize];
        float[] powerSpectrum = new float[fftSize / 2 + 1];

        try {
            for (int f = 0; f < numFrames; f++) {
                int start = f * frameShiftSamples;
                double mean = 0.0d;
                for (int i = 0; i < frameLengthSamples; i++) {
                    float scaled = normalizedSamples[start + i] * WAVEFORM_SCALE;
                    frameBuf[i] = scaled;
                    mean += scaled;
                }
                float dcOffset = (float) (mean / frameLengthSamples);
                for (int i = 0; i < frameLengthSamples; i++) {
                    frameBuf[i] -= dcOffset;
                }

                // Kaldi preemphasis (in-place backward, frameBuf[0] *= (1 - preemph))
                if (preemphasis != 0.0f) {
                    for (int i = frameLengthSamples - 1; i > 0; i--) {
                        frameBuf[i] -= preemphasis * frameBuf[i - 1];
                    }
                    frameBuf[0] -= preemphasis * frameBuf[0];
                }

                for (int i = 0; i < fftSize; i++) {
                    real[i] = (i < frameLengthSamples) ? (frameBuf[i] * window[i]) : 0.0d;
                    imag[i] = 0.0d;
                }

                fftInPlace(real, imag, fftSize);

                int half = fftSize / 2;
                for (int k = 0; k <= half; k++) {
                    powerSpectrum[k] = (float) (real[k] * real[k] + imag[k] * imag[k]);
                }

                float[] outMel = frames[f];
                for (int m = 0; m < numMelBins; m++) {
                    int binOffset = melBinStart[m];
                    float[] weights = melWeights[m];
                    float energy = 0.0f;
                    for (int k = 0; k < weights.length; k++) {
                        energy += weights[k] * powerSpectrum[binOffset + k];
                    }
                    outMel[m] = (float) Math.log(Math.max(energy, ENERGY_FLOOR));
                }
            }
            return frames;
        } catch (RuntimeException ex) {
            throw new FeatureExtractionException("Fbank feature extraction failed", ex);
        }
    }

    private void buildMelFilterBank(int sr, int nFft, int numFftBins, int melBins) {
        float nyquist = 0.5f * sr;
        float melLow = hzToMel(LOW_FREQ);
        float melHigh = hzToMel(nyquist);
        float melDelta = (melHigh - melLow) / (melBins + 1);
        float fftBinWidth = (float) sr / nFft;

        for (int bin = 0; bin < melBins; bin++) {
            float leftMel = melLow + bin * melDelta;
            float centerMel = melLow + (bin + 1) * melDelta;
            float rightMel = melLow + (bin + 2) * melDelta;

            int firstIndex = -1;
            int lastIndex = -1;
            float[] temp = new float[numFftBins + 1];

            for (int i = 0; i <= numFftBins; i++) {
                float freq = i * fftBinWidth;
                float mel = hzToMel(freq);
                if (mel > leftMel && mel < rightMel) {
                    float weight = (mel <= centerMel)
                            ? (mel - leftMel) / (centerMel - leftMel)
                            : (rightMel - mel) / (rightMel - centerMel);
                    if (weight > 0.0f) {
                        temp[i] = weight;
                        if (firstIndex == -1) {
                            firstIndex = i;
                        }
                        lastIndex = i;
                    }
                }
            }
            if (firstIndex == -1) {
                melBinStart[bin] = 0;
                melWeights[bin] = new float[0];
            } else {
                int len = lastIndex - firstIndex + 1;
                melBinStart[bin] = firstIndex;
                float[] compact = new float[len];
                System.arraycopy(temp, firstIndex, compact, 0, len);
                melWeights[bin] = compact;
            }
        }
    }

    private static float hzToMel(float freq) {
        return 1127.0f * (float) Math.log(1.0d + freq / 700.0d);
    }

    private static float[] buildWindow(String type, int length) {
        float[] win = new float[length];
        String normalized = type == null ? "hamming" : type.trim().toLowerCase();
        double a = 2.0d * Math.PI / Math.max(1, length - 1);
        for (int i = 0; i < length; i++) {
            win[i] = switch (normalized) {
                case "povey" -> (float) Math.pow(0.5d - 0.5d * Math.cos(a * i), 0.85d);
                case "hanning", "hann" -> (float) (0.5d - 0.5d * Math.cos(a * i));
                default -> (float) (0.54d - 0.46d * Math.cos(a * i)); // Kaldi hamming
            };
        }
        return win;
    }

    private static int nextPowerOfTwo(int value) {
        int n = 1;
        while (n < value) {
            n <<= 1;
        }
        return n;
    }

    private static void fftInPlace(double[] real, double[] imag, int n) {
        int j = 0;
        for (int i = 1; i < n; i++) {
            int bit = n >> 1;
            while ((j & bit) != 0) {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if (i < j) {
                double tr = real[i];
                real[i] = real[j];
                real[j] = tr;
                double ti = imag[i];
                imag[i] = imag[j];
                imag[j] = ti;
            }
        }

        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0d * Math.PI / len;
            double wlenR = Math.cos(ang);
            double wlenI = Math.sin(ang);
            int halfLen = len >> 1;
            for (int i = 0; i < n; i += len) {
                double wR = 1.0d;
                double wI = 0.0d;
                for (int k = 0; k < halfLen; k++) {
                    int uIdx = i + k;
                    int vIdx = uIdx + halfLen;
                    double vR = real[vIdx] * wR - imag[vIdx] * wI;
                    double vI = real[vIdx] * wI + imag[vIdx] * wR;
                    real[vIdx] = real[uIdx] - vR;
                    imag[vIdx] = imag[uIdx] - vI;
                    real[uIdx] += vR;
                    imag[uIdx] += vI;

                    double nextWR = wR * wlenR - wI * wlenI;
                    wI = wR * wlenI + wI * wlenR;
                    wR = nextWR;
                }
            }
        }
    }
}
