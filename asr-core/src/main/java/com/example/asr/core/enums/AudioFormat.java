package com.example.asr.core.enums;

public enum AudioFormat {
    WAV,
    PCM;

    public static AudioFormat fromExtensionOrName(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Audio format must not be blank");
        }
        String normalized = value.trim().toLowerCase();
        if (normalized.startsWith(".")) {
            normalized = normalized.substring(1);
        }
        return switch (normalized) {
            case "wav", "wave", "audio/wav", "audio/x-wav", "audio/wave" -> WAV;
            case "pcm", "raw", "s16le", "audio/pcm", "audio/l16" -> PCM;
            default -> throw new IllegalArgumentException("Unsupported audio format: " + value);
        };
    }
}
