package com.example.asr.audio.converter;

import com.example.asr.core.exception.InvalidAudioException;
import com.example.asr.core.exception.UnsupportedAudioFormatException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Converts PCM byte buffers (8/16/24/32-bit int or 32-bit IEEE float) into normalized mono float[-1, 1].
 */
public final class PcmConverter {

    private static final float INV_32768 = 1.0f / 32768.0f;
    private static final float INV_8388608 = 1.0f / 8388608.0f;
    private static final float INV_2147483648 = 1.0f / 2147483648.0f;

    private PcmConverter() {}

    public static float[] toMonoFloats(
            byte[] pcmBytes,
            int offset,
            int length,
            int channels,
            int bitsPerSample,
            boolean floatingPoint,
            boolean bigEndian) {
        if (channels <= 0) {
            throw new InvalidAudioException("Channel count must be >= 1, got: " + channels);
        }
        int bytesPerSample = bitsPerSample / 8;
        if (bytesPerSample <= 0 || bitsPerSample % 8 != 0) {
            throw new UnsupportedAudioFormatException("Unsupported bitsPerSample: " + bitsPerSample);
        }
        int frameSize = bytesPerSample * channels;
        if (length < 0 || offset < 0 || offset + length > pcmBytes.length) {
            throw new InvalidAudioException("Invalid PCM byte slice bounds");
        }
        int frameCount = length / frameSize;
        float[] mono = new float[frameCount];
        if (frameCount == 0) {
            return mono;
        }

        ByteBuffer buf = ByteBuffer.wrap(pcmBytes, offset, frameCount * frameSize)
                .order(bigEndian ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);

        for (int f = 0; f < frameCount; f++) {
            float sum = 0.0f;
            for (int ch = 0; ch < channels; ch++) {
                float sample = readSample(buf, bitsPerSample, floatingPoint, bigEndian);
                sum += sample;
            }
            float avg = channels == 1 ? sum : (sum / channels);
            mono[f] = clamp(avg);
        }
        return mono;
    }

    private static float readSample(ByteBuffer buf, int bitsPerSample, boolean floatingPoint, boolean bigEndian) {
        if (floatingPoint) {
            if (bitsPerSample == 32) {
                float v = buf.getFloat();
                return Float.isFinite(v) ? v : 0.0f;
            }
            if (bitsPerSample == 64) {
                double v = buf.getDouble();
                return Double.isFinite(v) ? (float) v : 0.0f;
            }
            throw new UnsupportedAudioFormatException("Unsupported IEEE float bit depth: " + bitsPerSample);
        }
        return switch (bitsPerSample) {
            case 8 -> ((buf.get() & 0xFF) - 128) / 128.0f;
            case 16 -> buf.getShort() * INV_32768;
            case 24 -> readSigned24Bit(buf, bigEndian) * INV_8388608;
            case 32 -> buf.getInt() * INV_2147483648;
            default -> throw new UnsupportedAudioFormatException("Unsupported PCM bit depth: " + bitsPerSample);
        };
    }

    private static int readSigned24Bit(ByteBuffer buf, boolean bigEndian) {
        int b0 = buf.get() & 0xFF;
        int b1 = buf.get() & 0xFF;
        int b2 = buf.get() & 0xFF;
        int value = bigEndian ? ((b0 << 16) | (b1 << 8) | b2) : ((b2 << 16) | (b1 << 8) | b0);
        if ((value & 0x800000) != 0) {
            value |= 0xFF000000;
        }
        return value;
    }

    private static float clamp(float v) {
        if (v > 1.0f) {
            return 1.0f;
        }
        if (v < -1.0f) {
            return -1.0f;
        }
        return v;
    }
}
