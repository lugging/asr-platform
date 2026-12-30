package com.example.asr.core.model;

public record RecognitionOptions(
        String language,
        boolean enableTimestamp,
        boolean enablePunctuation
) {
    public static RecognitionOptions defaults() {
        return new RecognitionOptions(null, false, false);
    }

    public String normalizedLanguage() {
        return (language == null || language.isBlank()) ? null : language.trim().toLowerCase();
    }
}
