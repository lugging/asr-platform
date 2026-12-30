package com.example.asr.application.port.output;

import com.example.asr.core.stream.StreamSampleFormat;

/**
 * Output port for stateful streaming PCM conversion, validation, carry-over buffering,
 * and band-limited resampling to the model's target sample rate.
 */
public interface StreamPcmChunkizer {

    void validateFrameOnArrival(byte[] data, StreamSampleFormat format);

    SessionAudioStream openStream(int sourceSampleRate, int targetSampleRate, StreamSampleFormat format);

    record DecodedPcmSlice(float[] targetRateSamples, long sourceSampleCount) {}

    interface SessionAudioStream {
        DecodedPcmSlice feed(byte[] chunk);

        float[] finishAndFlush();
    }
}
