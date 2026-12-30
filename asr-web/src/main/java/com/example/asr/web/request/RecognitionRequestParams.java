package com.example.asr.web.request;

import jakarta.validation.constraints.Size;

public record RecognitionRequestParams(
        @Size(max = 16, message = "language parameter must be <= 16 characters")
        String language,
        Boolean enableTimestamp,
        Boolean enablePunctuation
) {
    public boolean timestampEnabled() {
        return Boolean.TRUE.equals(enableTimestamp);
    }

    public boolean punctuationEnabled() {
        return Boolean.TRUE.equals(enablePunctuation);
    }
}
