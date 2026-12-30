package com.example.asr.application.port.output;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;

public interface SpeechRecognizer {

    RecognitionResult recognize(AudioData audio, RecognitionOptions options, RecognitionContext context);

    ModelDescriptor descriptor();

    default String modelName() {
        return descriptor().name();
    }

    default String modelVersion() {
        return descriptor().version();
    }
}
