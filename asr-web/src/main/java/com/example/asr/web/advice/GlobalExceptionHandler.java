package com.example.asr.web.advice;

import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.error.AsrErrorCode;
import com.example.asr.core.exception.AsrException;
import com.example.asr.web.filter.RequestIdFilter;
import com.example.asr.web.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Unified exception translator ensuring stack traces, ONNX native errors and server filesystem
 * paths are never exposed in HTTP responses.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(AsrException.class)
    public ResponseEntity<ApiResponse<Void>> handleAsrException(
            AsrException ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        AsrErrorCode code = ex.errorCode();
        // Sanitize internal failure details for 5xx errors while keeping safe client validation messages for 4xx
        String publicMessage = code.httpStatus() >= 500 ? code.defaultMessage() : sanitizeMessage(ex.getMessage(), code);
        return ResponseEntity.status(code.httpStatus())
                .body(ApiResponse.error(code, publicMessage, requestId));
    }

    @ExceptionHandler({CompletionException.class, ExecutionException.class})
    public ResponseEntity<ApiResponse<Void>> handleWrappedAsyncException(
            Exception ex, HttpServletRequest request) {
        Throwable cause = ex.getCause();
        if (cause instanceof AsrException asrEx) {
            return handleAsrException(asrEx, request);
        }
        return handleUnexpectedException(cause != null ? cause : ex, request);
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<ApiResponse<Void>> handleAsyncTimeout(
            AsyncRequestTimeoutException ex, HttpServletRequest request) {
        Object ctxObj = request != null ? request.getAttribute("asr.recognitionContext") : null;
        if (ctxObj instanceof RecognitionContext ctx) {
            ctx.cancel();
        }
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        AsrErrorCode code = AsrErrorCode.RECOGNITION_TIMEOUT;
        return ResponseEntity.status(code.httpStatus())
                .body(ApiResponse.error(code, code.defaultMessage(), requestId));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSize(
            MaxUploadSizeExceededException ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        AsrErrorCode code = AsrErrorCode.AUDIO_TOO_LARGE;
        return ResponseEntity.status(code.httpStatus())
                .body(ApiResponse.error(code, code.defaultMessage(), requestId));
    }

    @ExceptionHandler({
            MissingServletRequestPartException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentNotValidException.class,
            BindException.class,
            ConstraintViolationException.class,
            MultipartException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(
            Exception ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        AsrErrorCode code = AsrErrorCode.INVALID_REQUEST;
        return ResponseEntity.status(code.httpStatus())
                .body(ApiResponse.error(code, code.defaultMessage(), requestId));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(
            NoResourceFoundException ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        return ResponseEntity.status(ex.getStatusCode())
                .body(ApiResponse.error(AsrErrorCode.INVALID_REQUEST, "请求的资源不存在", requestId));
    }

    @ExceptionHandler(Throwable.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpectedException(
            Throwable ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.resolveOrGenerate(request);
        if (ex instanceof ErrorResponse errResp && errResp.getStatusCode().is4xxClientError()) {
            return ResponseEntity.status(errResp.getStatusCode())
                    .body(ApiResponse.error(AsrErrorCode.INVALID_REQUEST, AsrErrorCode.INVALID_REQUEST.defaultMessage(), requestId));
        }
        log.error("Unhandled system error requestId={}", requestId, ex);
        AsrErrorCode code = AsrErrorCode.INTERNAL_ERROR;
        return ResponseEntity.status(code.httpStatus())
                .body(ApiResponse.error(code, code.defaultMessage(), requestId));
    }

    private static String sanitizeMessage(String message, AsrErrorCode fallback) {
        if (message == null || message.isBlank()) {
            return fallback.defaultMessage();
        }
        if (message.contains("/") || message.contains("\\") || message.contains("ai.onnxruntime")) {
            return fallback.defaultMessage();
        }
        return message;
    }
}
