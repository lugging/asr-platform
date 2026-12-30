package com.example.asr.application.command;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Immutable audio payload with an independent lifecycle from the inbound HTTP request.
 */
public interface AudioSource {

    InputStream openStream() throws IOException;

    String filename();

    String contentType();

    long sizeBytes();

    static AudioSource ofBytes(byte[] bytes, String filename, String contentType) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        byte[] copy = bytes.clone();
        return new AudioSource() {
            @Override
            public InputStream openStream() {
                return new ByteArrayInputStream(copy);
            }

            @Override
            public String filename() {
                return filename == null ? "audio.wav" : filename;
            }

            @Override
            public String contentType() {
                return contentType;
            }

            @Override
            public long sizeBytes() {
                return copy.length;
            }
        };
    }
}
