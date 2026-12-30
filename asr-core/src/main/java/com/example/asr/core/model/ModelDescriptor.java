package com.example.asr.core.model;

import com.example.asr.core.enums.ModelCapability;
import java.util.Objects;
import java.util.Set;

public record ModelDescriptor(
        String name,
        String version,
        int sampleRate,
        Set<String> supportedLanguages,
        Set<ModelCapability> capabilities
) {
    public ModelDescriptor {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(version, "version must not be null");
        if (sampleRate <= 0) {
            throw new IllegalArgumentException("sampleRate must be positive");
        }
        supportedLanguages = supportedLanguages == null ? Set.of() : Set.copyOf(supportedLanguages);
        capabilities = capabilities == null ? Set.of() : Set.copyOf(capabilities);
    }

    public boolean supportsCapability(ModelCapability capability) {
        return capabilities.contains(capability);
    }

    public boolean supportsLanguage(String language) {
        if (language == null || language.isBlank() || supportedLanguages.isEmpty()) {
            return true;
        }
        return supportedLanguages.contains(language.trim().toLowerCase());
    }
}
