package com.example.asr.core.error;

public enum AsrErrorCode {
    SUCCESS("SUCCESS", 200, "识别成功", false),
    INVALID_REQUEST("ASR_1001", 400, "请求参数错误", false),
    UNSUPPORTED_AUDIO_FORMAT("ASR_1002", 415, "不支持的音频格式", false),
    AUDIO_TOO_LARGE("ASR_1003", 413, "文件或音频时长超限", false),
    AUDIO_DECODE_FAILED("ASR_1004", 422, "音频无法解码", false),
    UNSUPPORTED_CAPABILITY("ASR_1005", 422, "模型不支持所请求的能力", false),
    MODEL_NOT_READY("ASR_2001", 503, "模型未就绪", true),
    SERVICE_BUSY("ASR_2002", 503, "服务繁忙，识别队列已满", true),
    RECOGNITION_TIMEOUT("ASR_2003", 503, "语音识别处理超时", false),
    INFERENCE_FAILED("ASR_3001", 500, "语音识别推理执行失败", false),
    INTERNAL_ERROR("ASR_9999", 500, "未知系统异常", false);

    private final String code;
    private final int httpStatus;
    private final String defaultMessage;
    private final boolean retryable;

    AsrErrorCode(String code, int httpStatus, String defaultMessage, boolean retryable) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
        this.retryable = retryable;
    }

    public String code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }

    public boolean retryable() {
        return retryable;
    }
}
