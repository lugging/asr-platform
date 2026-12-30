package com.example.asr.paraformer.model;

import ai.onnxruntime.OnnxJavaType;
import java.util.Objects;
import java.util.Optional;

public record ModelContract(
        String speechInputName,
        OnnxJavaType speechInputType,
        int expectedFeatureDim,
        String lengthInputName,
        OnnxJavaType lengthInputType,
        String logitsOutputName,
        String tokenNumOutputName,
        Optional<String> timestampAlphasOutputName,
        Optional<String> timestampPeaksOutputName
) {
    public ModelContract {
        Objects.requireNonNull(speechInputName, "speechInputName must not be null");
        Objects.requireNonNull(speechInputType, "speechInputType must not be null");
        Objects.requireNonNull(lengthInputName, "lengthInputName must not be null");
        Objects.requireNonNull(lengthInputType, "lengthInputType must not be null");
        Objects.requireNonNull(logitsOutputName, "logitsOutputName must not be null");
        Objects.requireNonNull(tokenNumOutputName, "tokenNumOutputName must not be null");
        timestampAlphasOutputName = timestampAlphasOutputName == null ? Optional.empty() : timestampAlphasOutputName;
        timestampPeaksOutputName = timestampPeaksOutputName == null ? Optional.empty() : timestampPeaksOutputName;
    }
}
