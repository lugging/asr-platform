package com.example.asr.paraformer.model;

import com.example.asr.core.enums.ModelCapability;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optional `manifest.json` structure inside a versioned model bundle directory.
 */
public record ModelManifest(
        String name,
        String version,
        String modelFile,
        String sha256,
        String tokensFile,
        String cmvnFile,
        String configFile,
        Integer sampleRate,
        Integer predictorBias,
        List<String> languages,
        Set<ModelCapability> capabilities,
        Map<String, String> ioMapping
) {
}
