package com.example.asr.audio.decoder;

import com.example.asr.application.port.output.AudioDecoder;
import com.example.asr.audio.converter.PcmConverter;
import com.example.asr.audio.resampler.WindowedSincResampler;
import com.example.asr.audio.validator.AudioFormatValidator;
import com.example.asr.core.enums.AudioFormat;
import com.example.asr.core.exception.AudioTooLargeException;
import com.example.asr.core.exception.InvalidAudioException;
import com.example.asr.core.exception.UnsupportedAudioFormatException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.AudioSpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Deterministic WAV (PCM integer / IEEE float / WAVE_FORMAT_EXTENSIBLE) and raw S16LE PCM decoder.
 * Avoids platform-dependent AudioSystem SPI quirks and guards uncompressed byte size before allocating float arrays.
 */
public final class StandardAudioDecoder implements AudioDecoder {

    private static final int WAVE_FORMAT_PCM = 0x0001;
    private static final int WAVE_FORMAT_IEEE_FLOAT = 0x0003;
    private static final int WAVE_FORMAT_EXTENSIBLE = 0xFFFE;
    private static final long MAX_RAW_BYTES_CAP = 128L * 1024L * 1024L; // 128 MB defensive ceiling

    @Override
    public AudioData decode(InputStream input, String filename, String contentType, AudioSpec targetSpec) {
        byte[] rawBytes = readBoundedBytes(input, MAX_RAW_BYTES_CAP);
        if (rawBytes.length == 0) {
            throw new InvalidAudioException("Audio stream contains 0 bytes");
        }

        byte[] prefix = Arrays.copyOf(rawBytes, Math.min(rawBytes.length, 16));
        AudioFormat format = AudioFormatValidator.resolveAndValidateFormat(prefix, filename, contentType, targetSpec);

        return switch (format) {
            case WAV -> decodeWav(rawBytes, targetSpec);
            case PCM -> decodeRawPcm16Le(rawBytes, targetSpec);
        };
    }

    private AudioData decodeRawPcm16Le(byte[] rawBytes, AudioSpec spec) {
        if (rawBytes.length % 2 != 0) {
            throw new InvalidAudioException("Raw 16-bit PCM byte length must be even, got: " + rawBytes.length);
        }
        long frameCount = rawBytes.length / 2;
        AudioFormatValidator.validateDuration(frameCount, spec.targetSampleRate(), spec);
        float[] mono = PcmConverter.toMonoFloats(rawBytes, 0, rawBytes.length, 1, 16, false, false);
        return new AudioData(mono, spec.targetSampleRate(), 1);
    }

    private AudioData decodeWav(byte[] wav, AudioSpec spec) {
        if (wav.length < 44) {
            throw new InvalidAudioException("Truncated WAV file: fewer than 44 bytes");
        }
        ByteBuffer header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        String riff = readFourCc(header, 0);
        String wave = readFourCc(header, 8);
        if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) {
            throw new InvalidAudioException("Invalid RIFF/WAVE header");
        }

        int pos = 12;
        int audioFormat = -1;
        int channels = -1;
        int sampleRate = -1;
        int bitsPerSample = -1;
        int dataOffset = -1;
        int dataLength = -1;

        while (pos + 8 <= wav.length) {
            String chunkId = readFourCc(header, pos);
            long chunkSizeUnsigned = Integer.toUnsignedLong(header.getInt(pos + 4));
            int chunkDataStart = pos + 8;

            if ("fmt ".equals(chunkId)) {
                if (chunkSizeUnsigned < 16 || chunkDataStart + 16 > wav.length) {
                    throw new InvalidAudioException("Malformed WAV fmt chunk");
                }
                audioFormat = Short.toUnsignedInt(header.getShort(chunkDataStart));
                channels = Short.toUnsignedInt(header.getShort(chunkDataStart + 2));
                sampleRate = header.getInt(chunkDataStart + 4);
                bitsPerSample = Short.toUnsignedInt(header.getShort(chunkDataStart + 14));

                if (audioFormat == WAVE_FORMAT_EXTENSIBLE && chunkSizeUnsigned >= 40
                        && chunkDataStart + 26 <= wav.length) {
                    audioFormat = Short.toUnsignedInt(header.getShort(chunkDataStart + 24));
                }
            } else if ("data".equals(chunkId)) {
                int available = wav.length - chunkDataStart;
                dataOffset = chunkDataStart;
                dataLength = (int) Math.min(chunkSizeUnsigned, available);
                break;
            }

            long paddedChunk = chunkSizeUnsigned + (chunkSizeUnsigned & 1L);
            long nextPos = (long) chunkDataStart + paddedChunk;
            if (nextPos > wav.length || nextPos <= pos) {
                break;
            }
            pos = (int) nextPos;
        }

        if (audioFormat < 0 || dataOffset < 0) {
            throw new InvalidAudioException("WAV file missing fmt or data chunk");
        }
        if (audioFormat != WAVE_FORMAT_PCM && audioFormat != WAVE_FORMAT_IEEE_FLOAT) {
            throw new UnsupportedAudioFormatException(
                    "Unsupported WAV compression format tag: 0x" + Integer.toHexString(audioFormat));
        }
        if (channels <= 0 || channels > 8) {
            throw new UnsupportedAudioFormatException("Unsupported WAV channel count: " + channels);
        }
        if (sampleRate < 4000 || sampleRate > 192000) {
            throw new UnsupportedAudioFormatException("Unsupported WAV sample rate: " + sampleRate);
        }
        if (bitsPerSample <= 0 || bitsPerSample % 8 != 0) {
            throw new UnsupportedAudioFormatException("Unsupported WAV bit depth: " + bitsPerSample);
        }

        int frameSize = (bitsPerSample / 8) * channels;
        long frameCount = dataLength / frameSize;
        AudioFormatValidator.validateDuration(frameCount, sampleRate, spec);

        boolean isFloat = (audioFormat == WAVE_FORMAT_IEEE_FLOAT);
        float[] mono = PcmConverter.toMonoFloats(wav, dataOffset, dataLength, channels, bitsPerSample, isFloat, false);
        float[] resampled = WindowedSincResampler.resample(mono, sampleRate, spec.targetSampleRate());
        return new AudioData(resampled, spec.targetSampleRate(), 1);
    }

    private static String readFourCc(ByteBuffer buffer, int offset) {
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = buffer.get(offset + i);
        }
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static byte[] readBoundedBytes(InputStream input, long maxBytes) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024)) {
            byte[] buf = new byte[16 * 1024];
            long total = 0L;
            int read;
            while ((read = input.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new AudioTooLargeException("Audio stream exceeds maximum raw byte budget: " + maxBytes);
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new InvalidAudioException("Failed to read audio stream", ex);
        }
    }
}
