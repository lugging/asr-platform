package com.example.asr.core.stream;

/**
 * Supported binary PCM sample formats defined in API.md section 3.2.
 */
public enum StreamSampleFormat {
    INT16("int16", 2),
    FLOAT32("float32", 4);

    private final String wireName;
    private final int bytesPerSample;

    StreamSampleFormat(String wireName, int bytesPerSample) {
        this.wireName = wireName;
        this.bytesPerSample = bytesPerSample;
    }

    public String wireName() {
        return wireName;
    }

    public int bytesPerSample() {
        return bytesPerSample;
    }

    public static StreamSampleFormat fromWireStrict(String value) {
        if ("int16".equals(value)) {
            return INT16;
        }
        if ("float32".equals(value)) {
            return FLOAT32;
        }
        throw new StreamProtocolException(
                StreamWireErrorCode.BAD_CONFIG,
                "sample_format must be 'int16' or 'float32'");
    }
}
