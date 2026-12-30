package com.example.asr.audio.stream;

import com.example.asr.application.port.output.StreamPcmChunkizer;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.example.asr.core.stream.StreamWireErrorCode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Stateful streaming PCM converter & resampler:
 * 1. Carries over incomplete trailing bytes across arbitrary binary frame boundaries.
 * 2. Validates `float32` samples are finite and within [-1.0, 1.0].
 * 3. Rejects incomplete trailing sample bytes when `Done` arrives (`decode_error` per API.md 3.2).
 * 4. Performs stateful overlap-buffered sinc resampling from [8000, 384000] Hz to model sample rate.
 */
public final class StreamingPcmChunkizerAdapter implements StreamPcmChunkizer {

    private static final float INV_32768 = 1.0f / 32768.0f;

    @Override
    public void validateFrameOnArrival(byte[] data, StreamSampleFormat format) {
        if (data == null || data.length == 0 || format != StreamSampleFormat.FLOAT32) {
            return;
        }
        int usableBytes = data.length - (data.length % 4);
        if (usableBytes == 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(data, 0, usableBytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = usableBytes / 4;
        for (int i = 0; i < count; i++) {
            float sample = buf.getFloat();
            if (!Float.isFinite(sample) || Math.abs(sample) > 1.0f) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.BAD_AUDIO,
                        "float32 PCM samples must be finite and within [-1, 1]");
            }
        }
    }

    @Override
    public SessionAudioStream openStream(int sourceSampleRate, int targetSampleRate, StreamSampleFormat format) {
        if (sourceSampleRate < 8000 || sourceSampleRate > 384000) {
            throw new StreamProtocolException(
                    StreamWireErrorCode.BAD_CONFIG,
                    "sample_rate must be an integer between 8000 and 384000");
        }
        return new StatefulSessionAudioStream(sourceSampleRate, targetSampleRate, format);
    }

    private static final class StatefulSessionAudioStream implements SessionAudioStream {

        private final int sourceSampleRate;
        private final int targetSampleRate;
        private final StreamSampleFormat format;
        private byte[] carry = new byte[0];
        private float[] resampleTail = new float[0];
        private double sourcePhaseOffset = 0.0d;

        private StatefulSessionAudioStream(
                int sourceSampleRate,
                int targetSampleRate,
                StreamSampleFormat format) {
            this.sourceSampleRate = sourceSampleRate;
            this.targetSampleRate = targetSampleRate;
            this.format = format;
        }

        @Override
        public DecodedPcmSlice feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) {
                return new DecodedPcmSlice(new float[0], 0L);
            }
            int width = format.bytesPerSample();
            byte[] combined;
            if (carry.length == 0) {
                combined = chunk;
            } else {
                combined = new byte[carry.length + chunk.length];
                System.arraycopy(carry, 0, combined, 0, carry.length);
                System.arraycopy(chunk, 0, combined, carry.length, chunk.length);
            }

            int usableBytes = combined.length - (combined.length % width);
            if (usableBytes < combined.length) {
                carry = Arrays.copyOfRange(combined, usableBytes, combined.length);
            } else {
                carry = new byte[0];
            }

            int sampleCount = usableBytes / width;
            if (sampleCount == 0) {
                return new DecodedPcmSlice(new float[0], 0L);
            }

            float[] decoded = decodeSamples(combined, usableBytes, sampleCount);
            float[] resampled = resampleChunk(decoded, false);
            return new DecodedPcmSlice(resampled, sampleCount);
        }

        @Override
        public float[] finishAndFlush() {
            if (carry.length != 0) {
                throw new StreamProtocolException(
                        StreamWireErrorCode.DECODE_ERROR,
                        "audio stream ended with an incomplete PCM sample");
            }
            return resampleChunk(new float[0], true);
        }

        private float[] decodeSamples(byte[] bytes, int usableBytes, int sampleCount) {
            ByteBuffer buf = ByteBuffer.wrap(bytes, 0, usableBytes).order(ByteOrder.LITTLE_ENDIAN);
            float[] samples = new float[sampleCount];
            if (format == StreamSampleFormat.FLOAT32) {
                for (int i = 0; i < sampleCount; i++) {
                    float v = buf.getFloat();
                    if (!Float.isFinite(v) || Math.abs(v) > 1.0f) {
                        throw new StreamProtocolException(
                                StreamWireErrorCode.BAD_AUDIO,
                                "float32 PCM samples must be finite and within [-1, 1]");
                    }
                    samples[i] = v;
                }
            } else {
                for (int i = 0; i < sampleCount; i++) {
                    samples[i] = buf.getShort() * INV_32768;
                }
            }
            return samples;
        }

        private float[] resampleChunk(float[] input, boolean last) {
            if (sourceSampleRate == targetSampleRate) {
                return input;
            }
            if (!last && input.length == 0) {
                return new float[0];
            }

            // Combine history tail with new input for continuous phase resampling
            int lookahead = Math.max(24, (int) Math.ceil(18.0d * Math.max(1.0d, (double) sourceSampleRate / targetSampleRate)));
            float[] combined = new float[resampleTail.length + input.length];
            System.arraycopy(resampleTail, 0, combined, 0, resampleTail.length);
            System.arraycopy(input, 0, combined, resampleTail.length, input.length);

            if (combined.length == 0) {
                return new float[0];
            }

            double step = (double) sourceSampleRate / (double) targetSampleRate;
            double maxSrcIdx = last ? (combined.length - 1) : (combined.length - 1 - lookahead);
            if (maxSrcIdx < sourcePhaseOffset) {
                resampleTail = combined;
                return new float[0];
            }

            // If chunk is large enough, resample continuous window with exact phase progression
            int outCount = (int) Math.floor((maxSrcIdx - sourcePhaseOffset) / step) + 1;
            if (outCount <= 0) {
                resampleTail = combined;
                return new float[0];
            }

            double ratio = (double) targetSampleRate / (double) sourceSampleRate;
            double cutoff = Math.min(1.0d, ratio) * 0.94d;
            double support = 16.0d / cutoff;
            float[] out = new float[outCount];

            for (int i = 0; i < outCount; i++) {
                double srcPos = sourcePhaseOffset + i * step;
                int left = Math.max(0, (int) Math.floor(srcPos - support));
                int right = Math.min(combined.length - 1, (int) Math.ceil(srcPos + support));
                double sum = 0.0d;
                double weightSum = 0.0d;
                for (int j = left; j <= right; j++) {
                    double dist = srcPos - j;
                    if (Math.abs(dist) > support) {
                        continue;
                    }
                    double x = dist * cutoff;
                    double sinc = Math.abs(x) < 1e-9 ? 1.0d : Math.sin(Math.PI * x) / (Math.PI * x);
                    double winPos = (dist / support + 1.0d) * 0.5d;
                    double win = 0.42d
                            - 0.5d * Math.cos(2.0d * Math.PI * winPos)
                            + 0.08d * Math.cos(4.0d * Math.PI * winPos);
                    double w = sinc * win * cutoff;
                    sum += combined[j] * w;
                    weightSum += w;
                }
                float val = weightSum > 1e-8 ? (float) (sum / weightSum) : 0.0f;
                out[i] = Math.max(-1.0f, Math.min(1.0f, val));
            }

            double nextPhase = sourcePhaseOffset + outCount * step;
            int keepFrom = Math.max(0, (int) Math.floor(nextPhase - support) - 2);
            if (last) {
                resampleTail = new float[0];
                sourcePhaseOffset = 0.0d;
            } else {
                resampleTail = Arrays.copyOfRange(combined, keepFrom, combined.length);
                sourcePhaseOffset = nextPhase - keepFrom;
            }
            return out;
        }
    }
}
