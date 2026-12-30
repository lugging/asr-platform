package com.example.asr.audio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.asr.application.port.output.StreamPcmChunkizer.DecodedPcmSlice;
import com.example.asr.application.port.output.StreamPcmChunkizer.SessionAudioStream;
import com.example.asr.audio.stream.StreamingPcmChunkizerAdapter;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StreamingPcmChunkizerAdapterTest {

    private final StreamingPcmChunkizerAdapter adapter = new StreamingPcmChunkizerAdapter();

    @Test
    void carriesDanglingSampleBytesAcrossOddChunkBoundaries() {
        byte[] fullPcm = new byte[2000];
        ByteBuffer buf = ByteBuffer.wrap(fullPcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 1000; i++) {
            buf.putShort((short) (i * 10));
        }

        SessionAudioStream stream = adapter.openStream(16000, 16000, StreamSampleFormat.INT16);
        long totalSamples = 0;
        // Slice at 333-byte odd boundaries (splits 2-byte int16 samples across frames)
        for (int off = 0; off < fullPcm.length; off += 333) {
            byte[] slice = Arrays.copyOfRange(fullPcm, off, Math.min(fullPcm.length, off + 333));
            DecodedPcmSlice out = stream.feed(slice);
            totalSamples += out.sourceSampleCount();
        }
        float[] tail = stream.finishAndFlush();
        assertThat(tail).isEmpty();
        assertThat(totalSamples).isEqualTo(1000L);
    }

    @Test
    void rejectsIncompleteTrailingSampleAtDoneWithDecodeError1011() {
        SessionAudioStream stream = adapter.openStream(16000, 16000, StreamSampleFormat.INT16);
        stream.feed(new byte[]{1, 2, 3}); // 1 sample + 1 dangling byte
        assertThatThrownBy(stream::finishAndFlush)
                .isInstanceOf(StreamProtocolException.class)
                .satisfies(ex -> {
                    StreamProtocolException spe = (StreamProtocolException) ex;
                    assertThat(spe.wireCode()).isEqualTo("decode_error");
                    assertThat(spe.closeCode()).isEqualTo(1011);
                });
    }

    @ParameterizedTest
    @ValueSource(floats = {1.5f, -2.0f, Float.NaN, Float.POSITIVE_INFINITY})
    void rejectsOutOfRangeOrNonFiniteFloat32Samples(float invalidValue) {
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putFloat(0.25f);
        buf.putFloat(invalidValue);

        assertThatThrownBy(() -> adapter.validateFrameOnArrival(buf.array(), StreamSampleFormat.FLOAT32))
                .isInstanceOf(StreamProtocolException.class)
                .satisfies(ex -> {
                    StreamProtocolException spe = (StreamProtocolException) ex;
                    assertThat(spe.wireCode()).isEqualTo("bad_audio");
                    assertThat(spe.closeCode()).isEqualTo(1003);
                });
    }

    @Test
    void ignoresTrailingPartialBytesWhenValidatingFloat32Arrival() {
        ByteBuffer buf = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN);
        buf.putFloat(0.25f);
        buf.put((byte) 0).put((byte) 0).put((byte) 0);
        adapter.validateFrameOnArrival(buf.array(), StreamSampleFormat.FLOAT32);
    }

    @Test
    void resamples8kStreamChunksTo16kTargetRate() {
        int srcSamples = 8000; // 1.0s at 8kHz
        ByteBuffer buf = ByteBuffer.allocate(srcSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < srcSamples; i++) {
            short s = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / 8000.0) * 12000);
            buf.putShort(s);
        }
        byte[] raw = buf.array();

        SessionAudioStream stream = adapter.openStream(8000, 16000, StreamSampleFormat.INT16);
        int totalOut = 0;
        for (int off = 0; off < raw.length; off += 1600) {
            DecodedPcmSlice slice = stream.feed(Arrays.copyOfRange(raw, off, Math.min(raw.length, off + 1600)));
            totalOut += slice.targetRateSamples().length;
        }
        totalOut += stream.finishAndFlush().length;
        assertThat(totalOut).isBetween(15950, 16050);
    }
}
