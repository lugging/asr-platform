package com.example.asr.audio;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.asr.audio.decoder.StandardAudioDecoder;
import com.example.asr.core.enums.AudioFormat;
import com.example.asr.core.exception.AudioTooLargeException;
import com.example.asr.core.exception.UnsupportedAudioFormatException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.AudioSpec;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StandardAudioDecoderTest {

    private final StandardAudioDecoder decoder = new StandardAudioDecoder();
    private final AudioSpec spec = new AudioSpec(
            16000, 1, Duration.ofSeconds(5), Set.of(AudioFormat.WAV, AudioFormat.PCM));

    @Test
    void decodesStereo48kWavToMono16kFloat() {
        int srcRate = 48000;
        int frames = 24000; // 0.5 seconds
        byte[] wav = buildPcm16Wav(srcRate, 2, frames, 440.0);

        AudioData audio = decoder.decode(new ByteArrayInputStream(wav), "sample.wav", "audio/wav", spec);

        assertThat(audio.sampleRate()).isEqualTo(16000);
        assertThat(audio.channels()).isEqualTo(1);
        assertThat(audio.frameCount()).isEqualTo(8000);
        assertThat(audio.durationMillis()).isEqualTo(500L);
    }

    @Test
    void rejectsAudioExceedingMaxDuration() {
        byte[] wav = buildPcm16Wav(16000, 1, 16000 * 6, 440.0); // 6s > 5s limit

        assertThatThrownBy(() -> decoder.decode(new ByteArrayInputStream(wav), "long.wav", "audio/wav", spec))
                .isInstanceOf(AudioTooLargeException.class);
    }

    @Test
    void rejectsUnsupportedExtension() {
        byte[] fakeMp3 = "ID3-fake-mp3-payload".getBytes(StandardCharsets.US_ASCII);

        assertThatThrownBy(() -> decoder.decode(new ByteArrayInputStream(fakeMp3), "clip.mp3", "audio/mpeg", spec))
                .isInstanceOf(UnsupportedAudioFormatException.class);
    }

    private static byte[] buildPcm16Wav(int sampleRate, int channels, int frameCount, double freqHz) {
        int dataSize = frameCount * channels * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1); // PCM
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(sampleRate * channels * 2);
        buf.putShort((short) (channels * 2));
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);

        for (int i = 0; i < frameCount; i++) {
            short sample = (short) (Math.sin(2.0 * Math.PI * freqHz * i / sampleRate) * 12000);
            for (int c = 0; c < channels; c++) {
                buf.putShort(sample);
            }
        }
        return buf.array();
    }
}
