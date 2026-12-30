package com.example.asr.application.port.input;

import com.example.asr.application.command.RecognizeCommand;
import com.example.asr.core.model.RecognitionResult;
import java.util.concurrent.CompletionStage;

public interface RecognizeUseCase {

    CompletionStage<RecognitionResult> recognize(RecognizeCommand command);
}
