package com.example.asr.paraformer.frontend;

import com.example.asr.core.exception.ModelLoadException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Kaldi-style CMVN statistics used by FunASR Paraformer after LFR splicing:
 * normalized[d] = (input[d] + addShift[d]) * rescale[d].
 * Supports loading from FunASR `am.mvn` files or ONNX custom metadata (`neg_mean`, `inv_stddev`).
 */
public final class CmvnStats {

    private final float[] addShift;
    private final float[] rescale;

    public CmvnStats(float[] addShift, float[] rescale) {
        if (addShift == null || rescale == null || addShift.length == 0 || addShift.length != rescale.length) {
            throw new ModelLoadException("CMVN addShift and rescale must be non-empty and equal length");
        }
        this.addShift = Arrays.copyOf(addShift, addShift.length);
        this.rescale = Arrays.copyOf(rescale, rescale.length);
    }

    public static CmvnStats identity(int dim) {
        float[] shift = new float[dim];
        float[] scale = new float[dim];
        Arrays.fill(scale, 1.0f);
        return new CmvnStats(shift, scale);
    }

    public static CmvnStats fromCsvMetadata(String negMeanCsv, String invStddevCsv) {
        float[] shift = parseCsvFloats(negMeanCsv, "neg_mean");
        float[] scale = parseCsvFloats(invStddevCsv, "inv_stddev");
        return new CmvnStats(shift, scale);
    }

    public static CmvnStats fromAmMvnFile(Path mvnFile) {
        try {
            List<String> lines = Files.readAllLines(mvnFile);
            float[] shift = null;
            float[] scale = null;

            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.startsWith("<AddShift>") && i + 1 < lines.size()) {
                    shift = parseLearnRateCoefLine(lines.get(i + 1));
                } else if (line.startsWith("<Rescale>") && i + 1 < lines.size()) {
                    scale = parseLearnRateCoefLine(lines.get(i + 1));
                }
            }
            if (shift == null || scale == null) {
                throw new ModelLoadException("Failed to locate <AddShift> and <Rescale> in " + mvnFile.getFileName());
            }
            return new CmvnStats(shift, scale);
        } catch (IOException ex) {
            throw new ModelLoadException("Failed to read CMVN file: " + mvnFile.getFileName(), ex);
        }
    }

    public int dimension() {
        return addShift.length;
    }

    public void applyInPlace(float[] features, int frameCount, int dim) {
        int effectiveDim = Math.min(dim, addShift.length);
        for (int t = 0; t < frameCount; t++) {
            int base = t * dim;
            for (int d = 0; d < effectiveDim; d++) {
                features[base + d] = (features[base + d] + addShift[d]) * rescale[d];
            }
        }
    }

    private static float[] parseLearnRateCoefLine(String line) {
        int openBracket = line.indexOf('[');
        int closeBracket = line.lastIndexOf(']');
        if (openBracket < 0 || closeBracket <= openBracket) {
            throw new ModelLoadException("Malformed <LearnRateCoef> vector in am.mvn");
        }
        String body = line.substring(openBracket + 1, closeBracket).trim();
        if (body.isEmpty()) {
            throw new ModelLoadException("Empty <LearnRateCoef> vector in am.mvn");
        }
        String[] tokens = body.split("\\s+");
        float[] values = new float[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            values[i] = Float.parseFloat(tokens[i]);
        }
        return values;
    }

    private static float[] parseCsvFloats(String csv, String fieldName) {
        if (csv == null || csv.isBlank()) {
            throw new ModelLoadException("Missing CMVN metadata field: " + fieldName);
        }
        String[] parts = csv.trim().split(",");
        List<Float> list = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                list.add(Float.parseFloat(trimmed));
            }
        }
        float[] out = new float[list.size()];
        for (int i = 0; i < list.size(); i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
