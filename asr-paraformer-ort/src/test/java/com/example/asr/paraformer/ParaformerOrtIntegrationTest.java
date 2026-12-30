package com.example.asr.paraformer;

import static org.assertj.core.api.Assertions.assertThat;

import ai.onnxruntime.OrtEnvironment;
import com.example.asr.application.context.RecognitionContext;
import com.example.asr.audio.decoder.StandardAudioDecoder;
import com.example.asr.core.enums.AudioFormat;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.AudioSpec;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.core.model.RecognitionResult;
import com.example.asr.paraformer.decoder.ParaformerTokenDecoder;
import com.example.asr.paraformer.decoder.TokenPrediction;
import com.example.asr.paraformer.decoder.TokenVocabulary;
import com.example.asr.paraformer.resource.ParaformerBundleLoader;
import com.example.asr.paraformer.runtime.OnnxRuntimeConfig;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

class ParaformerOrtIntegrationTest {

    private static final Path LOCAL_REAL_MODEL_DIR =
            Path.of("/Users/liugang/work/github/paraformer_streaming/model-offline");

    @TempDir
    Path tempDir;

    @Test
    void loadsSyntheticBundleAndRunsConcurrentThreadSafeOnnxInference() throws Exception {
        SyntheticOnnxBundleBuilder.writeSyntheticParaformerBundle(tempDir);

        ParaformerBundleLoader loader = new ParaformerBundleLoader();
        ParaformerBundleLoader.BundleLoadSpec spec = new ParaformerBundleLoader.BundleLoadSpec(
                "paraformer-test",
                "1.0.0",
                tempDir,
                false,
                true,
                OnnxRuntimeConfig.defaultCpu());

        try (ParaformerBundleLoader.LoadedBundle bundle = loader.load(OrtEnvironment.getEnvironment(), spec)) {
            float[] samples = new float[8000]; // 0.5s @ 16kHz -> 48 Fbank frames -> 8 LFR frames
            for (int i = 0; i < samples.length; i++) {
                samples[i] = (float) (0.2 * Math.sin(2.0 * Math.PI * 300.0 * i / 16000.0));
            }
            AudioData audio = new AudioData(samples, 16000, 1);

            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<RecognitionResult>> tasks = new ArrayList<>();
                for (int i = 0; i < 12; i++) {
                    int idx = i;
                    tasks.add(() -> bundle.recognizer().recognize(
                            audio,
                            RecognitionOptions.defaults(),
                            new RecognitionContext("concurrent-" + idx, Duration.ofSeconds(5))));
                }
                List<Future<RecognitionResult>> futures = pool.invokeAll(tasks);
                for (Future<RecognitionResult> f : futures) {
                    RecognitionResult res = f.get();
                    assertThat(res.text()).isEqualTo("你".repeat(8));
                    assertThat(res.audioDurationMs()).isEqualTo(500L);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void preservesRepeatedChineseCharactersAndJoinsBpeTokens() {
        TokenVocabulary vocab = new TokenVocabulary(
                new String[]{"<blank>", "<s>", "</s>", "谢", "hel@@", "lo", "世", "界"});
        ParaformerTokenDecoder decoder = new ParaformerTokenDecoder(vocab, 1);

        // Paraformer must NOT collapse repeated tokens ("谢谢") and must trim trailing predictor_bias=1 token
        TokenPrediction prediction = new TokenPrediction(new int[]{3, 3, 4, 5, 6, 7, 2}, 7);
        assertThat(decoder.decode(prediction)).isEqualTo("谢谢hello世界");
    }

    static boolean hasLocalRealParaformerModel() {
        return Files.isRegularFile(LOCAL_REAL_MODEL_DIR.resolve("model.int8.onnx"))
                && Files.isRegularFile(LOCAL_REAL_MODEL_DIR.resolve("test_wavs/1.wav"));
    }

    @Test
    @EnabledIf("hasLocalRealParaformerModel")
    void recognizesSpeechWithRealLocalParaformerOnnxModel() throws Exception {
        ParaformerBundleLoader loader = new ParaformerBundleLoader();
        ParaformerBundleLoader.BundleLoadSpec spec = new ParaformerBundleLoader.BundleLoadSpec(
                "paraformer-offline-real",
                "1.0.0",
                LOCAL_REAL_MODEL_DIR,
                false,
                true,
                OnnxRuntimeConfig.defaultCpu());

        StandardAudioDecoder audioDecoder = new StandardAudioDecoder();
        AudioSpec audioSpec = new AudioSpec(16000, 1, Duration.ofSeconds(60), Set.of(AudioFormat.WAV));

        try (ParaformerBundleLoader.LoadedBundle bundle = loader.load(OrtEnvironment.getEnvironment(), spec);
             InputStream wavIn = Files.newInputStream(LOCAL_REAL_MODEL_DIR.resolve("test_wavs/1.wav"))) {

            AudioData audio = audioDecoder.decode(wavIn, "1.wav", "audio/wav", audioSpec);
            RecognitionResult result = bundle.recognizer().recognize(
                    audio,
                    RecognitionOptions.defaults(),
                    new RecognitionContext("real-wav-1", Duration.ofSeconds(15)));

            assertThat(result.text()).isNotBlank();
            assertThat(result.audioDurationMs()).isGreaterThan(1000L);
            assertThat(result.rtf()).isLessThan(1.0d);
        }
    }
}
