package com.example.asr.web.mapper;

import com.example.asr.application.command.AudioSource;
import com.example.asr.application.command.RecognizeCommand;
import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.exception.AudioTooLargeException;
import com.example.asr.core.exception.InvalidAudioException;
import com.example.asr.core.exception.InvalidRequestException;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.web.request.RecognitionRequestParams;
import com.example.asr.web.response.ApiResponse;
import com.example.asr.web.response.RecognitionPayload;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import org.springframework.web.multipart.MultipartFile;

/**
 * Translates HTTP multipart inputs into immutable application commands before async handoff,
 * guaranteeing that temporary Servlet multipart files are never accessed after container cleanup.
 */
public final class AsrRequestMapper {

    private final Duration requestTimeout;
    private final long maxUploadBytes;

    public AsrRequestMapper(Duration requestTimeout, long maxUploadBytes) {
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout must not be null");
        this.maxUploadBytes = maxUploadBytes;
    }

    public RecognizeCommand toCommand(
            MultipartFile file,
            RecognitionRequestParams params,
            String requestId) {
        if (file == null || file.isEmpty()) {
            throw new InvalidRequestException("Multipart 'file' must be provided and non-empty");
        }
        if (maxUploadBytes > 0 && file.getSize() > maxUploadBytes) {
            throw new AudioTooLargeException(
                    "Uploaded file size " + file.getSize() + " exceeds maximum allowed " + maxUploadBytes + " bytes");
        }

        byte[] audioBytes;
        try {
            audioBytes = file.getBytes();
        } catch (IOException ex) {
            throw new InvalidAudioException("Failed to read uploaded multipart audio file", ex);
        }

        AudioSource source = AudioSource.ofBytes(
                audioBytes,
                file.getOriginalFilename(),
                file.getContentType());

        RecognitionOptions options = params == null
                ? RecognitionOptions.defaults()
                : new RecognitionOptions(
                        params.language(),
                        params.timestampEnabled(),
                        params.punctuationEnabled());

        RecognitionContext context = new RecognitionContext(requestId, requestTimeout);
        return new RecognizeCommand(source, options, context);
    }

    public ApiResponse<RecognitionPayload> toResponse(String requestId, RecognitionResult result) {
        RecognitionPayload payload = new RecognitionPayload(
                result.text(),
                result.modelName(),
                result.modelVersion(),
                result.audioDurationMs(),
                result.processingTimeMs(),
                result.timestamps());
        return ApiResponse.success(requestId, payload);
    }
}
