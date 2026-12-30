package com.example.asr.audio.validator;

import com.example.asr.core.enums.AudioFormat;
import com.example.asr.core.exception.AudioTooLargeException;
import com.example.asr.core.exception.UnsupportedAudioFormatException;
import com.example.asr.core.model.AudioSpec;

public final class AudioFormatValidator {

    private AudioFormatValidator() {}

    public static AudioFormat resolveAndValidateFormat(
            byte[] headerPrefix,
            String filename,
            String contentType,
            AudioSpec spec) {
        AudioFormat detected = detectFromHeader(headerPrefix);
        if (detected == null) {
            detected = detectFromMetadata(filename, contentType);
        }
        if (detected == null) {
            throw new UnsupportedAudioFormatException(
                    "Unable to determine audio format from header, filename or contentType");
        }
        if (!spec.allowedFormats().contains(detected)) {
            throw new UnsupportedAudioFormatException(
                    "Audio format " + detected + " is not permitted; allowed=" + spec.allowedFormats());
        }
        return detected;
    }

    public static void validateDuration(long frameCount, int sampleRate, AudioSpec spec) {
        if (sampleRate <= 0) {
            throw new UnsupportedAudioFormatException("Invalid audio sample rate: " + sampleRate);
        }
        long maxFrames = spec.maxFrameCountForRate(sampleRate);
        if (frameCount > maxFrames) {
            double actualSeconds = (double) frameCount / sampleRate;
            throw new AudioTooLargeException(String.format(
                    "Decoded audio duration %.2fs exceeds maximum allowed %ds",
                    actualSeconds, spec.maxDuration().toSeconds()));
        }
    }

    private static AudioFormat detectFromHeader(byte[] prefix) {
        if (prefix != null && prefix.length >= 12) {
            boolean isRiff = prefix[0] == 'R' && prefix[1] == 'I' && prefix[2] == 'F' && prefix[3] == 'F';
            boolean isWave = prefix[8] == 'W' && prefix[9] == 'A' && prefix[10] == 'V' && prefix[11] == 'E';
            if (isRiff && isWave) {
                return AudioFormat.WAV;
            }
        }
        return null;
    }

    private static AudioFormat detectFromMetadata(String filename, String contentType) {
        if (filename != null && !filename.isBlank()) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot < filename.length() - 1) {
                String ext = filename.substring(dot + 1);
                try {
                    return AudioFormat.fromExtensionOrName(ext);
                } catch (IllegalArgumentException ignored) {
                    throw new UnsupportedAudioFormatException("Unsupported file extension: ." + ext);
                }
            }
        }
        if (contentType != null && !contentType.isBlank()) {
            String baseType = contentType.split(";")[0].trim();
            if (!"application/octet-stream".equalsIgnoreCase(baseType)
                    && !"multipart/form-data".equalsIgnoreCase(baseType)) {
                try {
                    return AudioFormat.fromExtensionOrName(baseType);
                } catch (IllegalArgumentException ignored) {
                    throw new UnsupportedAudioFormatException("Unsupported Content-Type: " + baseType);
                }
            }
        }
        return null;
    }
}
