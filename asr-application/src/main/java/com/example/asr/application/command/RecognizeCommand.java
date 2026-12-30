package com.example.asr.application.command;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.model.RecognitionOptions;
import java.util.Objects;

public record RecognizeCommand(
        AudioSource audio,
        RecognitionOptions options,
        RecognitionContext context
) {
    public RecognizeCommand {
        Objects.requireNonNull(audio, "audio must not be null");
        options = options == null ? RecognitionOptions.defaults() : options;
        Objects.requireNonNull(context, "context must not be null");
    }
}
