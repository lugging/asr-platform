package com.example.asr.web.controller;

import com.example.asr.application.command.RecognizeCommand;
import com.example.asr.application.port.input.RecognizeUseCase;
import com.example.asr.web.filter.RequestIdFilter;
import com.example.asr.web.mapper.AsrRequestMapper;
import com.example.asr.web.request.RecognitionRequestParams;
import com.example.asr.web.response.ApiResponse;
import com.example.asr.web.response.RecognitionPayload;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.springframework.web.multipart.MultipartFile;

@Validated
@RestController
@RequestMapping("/api/v1/asr")
public class AsrController {

    private final RecognizeUseCase recognizeUseCase;
    private final AsrRequestMapper mapper;

    public AsrController(RecognizeUseCase recognizeUseCase, AsrRequestMapper mapper) {
        this.recognizeUseCase = Objects.requireNonNull(recognizeUseCase, "recognizeUseCase must not be null");
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
    }

    @PostMapping(
            value = "/recognitions",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public CompletableFuture<ApiResponse<RecognitionPayload>> recognize(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @Valid @ModelAttribute RecognitionRequestParams params,
            HttpServletRequest servletRequest) {

        String requestId = RequestIdFilter.resolveOrGenerate(servletRequest);
        RecognizeCommand command = mapper.toCommand(file, params, requestId);

        // Propagate client disconnect / servlet async timeout to cooperative native cancellation
        if (servletRequest != null) {
            servletRequest.setAttribute("asr.recognitionContext", command.context());
        }

        return recognizeUseCase.recognize(command)
                .thenApply(result -> mapper.toResponse(requestId, result))
                .toCompletableFuture();
    }
}
