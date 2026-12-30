package com.example.asr.web.response;

import com.example.asr.core.error.AsrErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiResponse<T>(
        String code,
        String message,
        String requestId,
        Boolean retryable,
        T data
) {
    public static <T> ApiResponse<T> success(String requestId, T data) {
        return new ApiResponse<>(
                AsrErrorCode.SUCCESS.code(),
                AsrErrorCode.SUCCESS.defaultMessage(),
                requestId,
                null,
                data);
    }

    public static ApiResponse<Void> error(AsrErrorCode errorCode, String message, String requestId) {
        String safeMessage = (message == null || message.isBlank()) ? errorCode.defaultMessage() : message;
        return new ApiResponse<>(
                errorCode.code(),
                safeMessage,
                requestId,
                errorCode.retryable(),
                null);
    }
}
