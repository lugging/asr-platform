package com.example.asr.paraformer.resource;

import ai.onnxruntime.OnnxModelMetadata;
import ai.onnxruntime.OrtEnvironment;
import com.example.asr.application.context.RecognitionContext;
import com.example.asr.core.enums.ModelCapability;
import com.example.asr.core.exception.ModelLoadException;
import com.example.asr.core.model.AudioData;
import com.example.asr.core.model.ModelDescriptor;
import com.example.asr.core.model.RecognitionOptions;
import com.example.asr.paraformer.decoder.ParaformerTokenDecoder;
import com.example.asr.paraformer.decoder.TokenVocabulary;
import com.example.asr.paraformer.engine.ParaformerRecognizer;
import com.example.asr.paraformer.frontend.CmvnStats;
import com.example.asr.paraformer.frontend.FrontendConfig;
import com.example.asr.paraformer.frontend.ParaformerFrontend;
import com.example.asr.paraformer.model.ModelContract;
import com.example.asr.paraformer.model.ModelContractValidator;
import com.example.asr.paraformer.model.ModelManifest;
import com.example.asr.paraformer.runtime.OnnxModelExecutor;
import com.example.asr.paraformer.runtime.OnnxModelRuntime;
import com.example.asr.paraformer.runtime.OnnxRuntimeConfig;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

/**
 * Loads, validates, checksums and warms up a versioned Paraformer model bundle from disk.
 * Supports both FunASR bundle layouts (`model.onnx` / `model_quant.onnx` + `am.mvn` + `tokens.json` + `config.yaml`)
 * and sherpa-onnx exported Paraformer bundles (`model.int8.onnx` + `tokens.txt` + embedded ONNX metadata).
 */
public final class ParaformerBundleLoader {

    private static final Logger log = LoggerFactory.getLogger(ParaformerBundleLoader.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    public record LoadedBundle(
            ParaformerRecognizer recognizer,
            OnnxModelRuntime runtime,
            ModelContract contract,
            Path resolvedDirectory
    ) implements AutoCloseable {
        @Override
        public void close() {
            runtime.close();
        }
    }

    public record BundleLoadSpec(
            String modelName,
            String modelVersion,
            Path baseDirectory,
            boolean verifyChecksum,
            boolean warmupEnabled,
            OnnxRuntimeConfig runtimeConfig
    ) {}

    public LoadedBundle load(OrtEnvironment environment, BundleLoadSpec spec) {
        Path bundleDir = resolveBundleDirectory(spec.baseDirectory(), spec.modelVersion());
        if (!Files.isDirectory(bundleDir)) {
            throw new ModelLoadException("Model bundle directory does not exist: " + bundleDir.getFileName());
        }

        Optional<ModelManifest> manifestOpt = readManifestIfPresent(bundleDir.resolve("manifest.json"));
        Path onnxFile = resolveModelFile(bundleDir, manifestOpt);
        if (spec.verifyChecksum() && manifestOpt.isPresent()
                && manifestOpt.get().sha256() != null
                && !manifestOpt.get().sha256().isBlank()) {
            verifySha256(onnxFile, manifestOpt.get().sha256());
        }

        OnnxModelRuntime runtime = new OnnxModelRuntime(environment, onnxFile, spec.runtimeConfig());
        try {
            OnnxModelMetadata onnxMeta = runtime.metadata();
            FrontendConfig frontendConfig = resolveFrontendConfig(bundleDir, manifestOpt, onnxMeta);
            CmvnStats cmvnStats = resolveCmvnStats(bundleDir, manifestOpt, onnxMeta, frontendConfig.outputFeatureDim());
            TokenVocabulary vocabulary = resolveVocabulary(bundleDir, manifestOpt);
            int predictorBias = resolvePredictorBias(bundleDir, manifestOpt, onnxMeta);

            Map<String, String> ioMapping = manifestOpt.map(ModelManifest::ioMapping).orElse(Map.of());
            ModelContract contract = ModelContractValidator.inspectAndValidate(
                    runtime.rawSessionForInspection(),
                    frontendConfig.outputFeatureDim(),
                    ioMapping);

            ParaformerFrontend frontend = new ParaformerFrontend(frontendConfig, cmvnStats);
            ParaformerTokenDecoder decoder = new ParaformerTokenDecoder(vocabulary, predictorBias);
            OnnxModelExecutor executor = new OnnxModelExecutor(runtime, contract);

            Set<String> languages = manifestOpt.map(ModelManifest::languages)
                    .filter(l -> !l.isEmpty())
                    .map(list -> Set.copyOf(list.stream().map(String::toLowerCase).toList()))
                    .orElse(Set.of("zh", "en", "auto"));
            Set<ModelCapability> capabilities = manifestOpt.map(ModelManifest::capabilities)
                    .orElse(Set.of());

            ModelDescriptor descriptor = new ModelDescriptor(
                    spec.modelName(),
                    spec.modelVersion(),
                    frontendConfig.sampleRate(),
                    languages,
                    capabilities);

            ParaformerRecognizer recognizer = new ParaformerRecognizer(frontend, executor, decoder, descriptor);

            if (spec.warmupEnabled()) {
                runWarmup(recognizer, frontendConfig.sampleRate());
            }

            log.info(
                    "Loaded Paraformer bundle name={} version={} file={} vocabSize={} featureDim={} predictorBias={}",
                    descriptor.name(),
                    descriptor.version(),
                    onnxFile.getFileName(),
                    vocabulary.size(),
                    frontendConfig.outputFeatureDim(),
                    predictorBias);

            return new LoadedBundle(recognizer, runtime, contract, bundleDir);
        } catch (RuntimeException ex) {
            runtime.close();
            throw ex;
        }
    }

    private static Path resolveBundleDirectory(Path baseDir, String version) {
        Path versioned = baseDir.resolve(version);
        if (Files.isDirectory(versioned)) {
            return versioned;
        }
        return baseDir;
    }

    private static Optional<ModelManifest> readManifestIfPresent(Path manifestPath) {
        if (!Files.isRegularFile(manifestPath)) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readValue(manifestPath.toFile(), ModelManifest.class));
        } catch (IOException ex) {
            throw new ModelLoadException("Failed to parse manifest.json", ex);
        }
    }

    private static Path resolveModelFile(Path dir, Optional<ModelManifest> manifest) {
        if (manifest.isPresent() && manifest.get().modelFile() != null && !manifest.get().modelFile().isBlank()) {
            Path explicit = dir.resolve(manifest.get().modelFile());
            if (!Files.isRegularFile(explicit)) {
                throw new ModelLoadException("Configured model file missing: " + explicit.getFileName());
            }
            return explicit;
        }
        for (String candidate : List.of("model.onnx", "model.int8.onnx", "model_quant.onnx")) {
            Path p = dir.resolve(candidate);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        throw new ModelLoadException("No ONNX model file (model.onnx / model.int8.onnx / model_quant.onnx) found in bundle");
    }

    private static FrontendConfig resolveFrontendConfig(
            Path dir, Optional<ModelManifest> manifest, OnnxModelMetadata onnxMeta) {
        int sampleRate = manifest.map(ModelManifest::sampleRate).orElse(16000);
        int lfrM = onnxMeta.getCustomMetadataValue("lfr_window_size")
                .map(Integer::parseInt)
                .orElse(7);
        int lfrN = onnxMeta.getCustomMetadataValue("lfr_window_shift")
                .map(Integer::parseInt)
                .orElse(6);

        Path yamlPath = resolveOptionalFile(dir, manifest.map(ModelManifest::configFile), List.of("config.yaml", "configuration.yaml"));
        if (yamlPath != null) {
            try (InputStream in = Files.newInputStream(yamlPath)) {
                Object parsed = new Yaml().load(in);
                if (parsed instanceof Map<?, ?> root) {
                    Object frontendConf = root.get("frontend_conf");
                    if (frontendConf instanceof Map<?, ?> fc) {
                        if (fc.get("fs") instanceof Number n) {
                            sampleRate = n.intValue();
                        }
                        if (fc.get("lfr_m") instanceof Number n) {
                            lfrM = n.intValue();
                        }
                        if (fc.get("lfr_n") instanceof Number n) {
                            lfrN = n.intValue();
                        }
                    }
                }
            } catch (Exception ex) {
                throw new ModelLoadException("Failed to parse frontend_conf from " + yamlPath.getFileName(), ex);
            }
        }
        return new FrontendConfig(sampleRate, 80, 25.0f, 10.0f, 0.97f, "hamming", lfrM, lfrN);
    }

    private static CmvnStats resolveCmvnStats(
            Path dir, Optional<ModelManifest> manifest, OnnxModelMetadata onnxMeta, int expectedDim) {
        Path mvnPath = resolveOptionalFile(dir, manifest.map(ModelManifest::cmvnFile), List.of("am.mvn", "cmvn.mvn"));
        if (mvnPath != null) {
            return CmvnStats.fromAmMvnFile(mvnPath);
        }
        Optional<String> negMean = onnxMeta.getCustomMetadataValue("neg_mean");
        Optional<String> invStd = onnxMeta.getCustomMetadataValue("inv_stddev");
        if (negMean.isPresent() && invStd.isPresent()) {
            return CmvnStats.fromCsvMetadata(negMean.get(), invStd.get());
        }
        throw new ModelLoadException(
                "Missing CMVN normalization data: neither am.mvn file nor ONNX metadata (neg_mean/inv_stddev) present; expectedDim="
                        + expectedDim);
    }

    private static TokenVocabulary resolveVocabulary(Path dir, Optional<ModelManifest> manifest) {
        Path vocabPath = resolveOptionalFile(
                dir, manifest.map(ModelManifest::tokensFile), List.of("tokens.json", "tokens.txt"));
        if (vocabPath == null) {
            throw new ModelLoadException("Missing vocabulary file (tokens.json or tokens.txt) in model bundle");
        }
        return TokenVocabulary.load(vocabPath);
    }

    private static int resolvePredictorBias(
            Path dir, Optional<ModelManifest> manifest, OnnxModelMetadata onnxMeta) {
        if (manifest.isPresent() && manifest.get().predictorBias() != null) {
            return manifest.get().predictorBias();
        }
        Optional<String> metaBias = onnxMeta.getCustomMetadataValue("predictor_bias");
        if (metaBias.isPresent()) {
            return Integer.parseInt(metaBias.get().trim());
        }
        Path yamlPath = resolveOptionalFile(dir, manifest.map(ModelManifest::configFile), List.of("config.yaml"));
        if (yamlPath != null) {
            try (InputStream in = Files.newInputStream(yamlPath)) {
                Object parsed = new Yaml().load(in);
                if (parsed instanceof Map<?, ?> root && root.get("model_conf") instanceof Map<?, ?> mc) {
                    if (mc.get("predictor_bias") instanceof Number n) {
                        return n.intValue();
                    }
                }
            } catch (Exception ex) {
                throw new ModelLoadException("Failed to read predictor_bias from config.yaml", ex);
            }
        }
        // Standard FunASR Paraformer uses predictor_bias=1 when EOS token is included in CIF count,
        // while sherpa-onnx exported Paraformer strips tail inside graph (predictor_bias=0).
        boolean sherpaExport = onnxMeta.getCustomMetadataValue("neg_mean").isPresent();
        return sherpaExport ? 0 : 1;
    }

    private static Path resolveOptionalFile(Path dir, Optional<String> configured, List<String> defaults) {
        if (configured.isPresent() && !configured.get().isBlank()) {
            Path p = dir.resolve(configured.get());
            if (!Files.isRegularFile(p)) {
                throw new ModelLoadException("Configured bundle resource not found: " + p.getFileName());
            }
            return p;
        }
        for (String name : defaults) {
            Path p = dir.resolve(name);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private static void verifySha256(Path file, String expectedHex) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) != -1) {
                    digest.update(buf, 0, r);
                }
            }
            String actualHex = HexFormat.of().formatHex(digest.digest());
            if (!actualHex.equalsIgnoreCase(expectedHex.trim())) {
                throw new ModelLoadException("SHA-256 checksum mismatch for " + file.getFileName());
            }
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new ModelLoadException("Failed to compute SHA-256 checksum for " + file.getFileName(), ex);
        }
    }

    private static void runWarmup(ParaformerRecognizer recognizer, int sampleRate) {
        // 0.5 seconds of low-amplitude synthetic tone to trigger ONNX JIT/arena allocation
        int samplesCount = sampleRate / 2;
        float[] samples = new float[samplesCount];
        for (int i = 0; i < samplesCount; i++) {
            samples[i] = (float) (0.01d * Math.sin(2.0d * Math.PI * 440.0d * i / sampleRate));
        }
        AudioData warmupAudio = new AudioData(samples, sampleRate, 1);
        RecognitionContext ctx = new RecognitionContext("asr-warmup", Duration.ofSeconds(30));
        recognizer.recognize(warmupAudio, RecognitionOptions.defaults(), ctx);
    }
}
