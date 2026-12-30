package com.example.asr.web.response;

import com.example.asr.core.model.WordTimestamp;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record RecognitionPayload(
        String text,
        String model,
        String modelVersion,
        long audioDurationMs,
        long processingTimeMs,
        List<WordTimestamp> timestamps
) {
}
