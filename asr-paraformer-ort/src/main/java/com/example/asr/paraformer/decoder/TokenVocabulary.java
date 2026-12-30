package com.example.asr.paraformer.decoder;

import com.example.asr.core.exception.ModelLoadException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Loads Paraformer vocabulary from either FunASR `tokens.json` (JSON string array)
 * or sherpa-onnx / Kaldi `tokens.txt` (`<token> <id>` or `<token>` per line).
 */
public final class TokenVocabulary {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String[] idToToken;
    private final int blankId;
    private final int sosId;
    private final int eosId;

    public TokenVocabulary(String[] idToToken) {
        if (idToToken == null || idToToken.length == 0) {
            throw new ModelLoadException("Vocabulary must not be empty");
        }
        this.idToToken = idToToken.clone();
        this.blankId = findId(idToToken, "<blank>", 0);
        this.sosId = findId(idToToken, "<s>", 1);
        this.eosId = findId(idToToken, "</s>", 2);
    }

    public static TokenVocabulary load(Path tokensFile) {
        String name = tokensFile.getFileName().toString().toLowerCase();
        try {
            if (name.endsWith(".json")) {
                return loadJson(tokensFile);
            }
            return loadTxt(tokensFile);
        } catch (IOException ex) {
            throw new ModelLoadException("Failed to load vocabulary file: " + tokensFile.getFileName(), ex);
        }
    }

    private static TokenVocabulary loadJson(Path file) throws IOException {
        String content = Files.readString(file, StandardCharsets.UTF_8).trim();
        if (content.startsWith("[")) {
            List<String> list = MAPPER.readValue(content, new TypeReference<>() {});
            return new TokenVocabulary(list.toArray(String[]::new));
        }
        Map<String, Integer> map = MAPPER.readValue(content, new TypeReference<>() {});
        int maxId = map.values().stream().mapToInt(Integer::intValue).max().orElse(-1);
        if (maxId < 0) {
            throw new ModelLoadException("Empty JSON token map in " + file.getFileName());
        }
        String[] table = new String[maxId + 1];
        map.forEach((tok, id) -> {
            if (id >= 0 && id < table.length) {
                table[id] = tok;
            }
        });
        return new TokenVocabulary(table);
    }

    private static TokenVocabulary loadTxt(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<String> sequential = new ArrayList<>(lines.size());
        int maxExplicitId = -1;
        List<Map.Entry<String, Integer>> indexedEntries = new ArrayList<>(lines.size());
        boolean allIndexed = true;

        for (String rawLine : lines) {
            if (rawLine == null || rawLine.isBlank()) {
                continue;
            }
            String trimmed = rawLine.trim();
            int lastSpace = trimmed.lastIndexOf(' ');
            if (lastSpace > 0) {
                String tokenPart = trimmed.substring(0, lastSpace).trim();
                String idPart = trimmed.substring(lastSpace + 1).trim();
                try {
                    int id = Integer.parseInt(idPart);
                    indexedEntries.add(Map.entry(tokenPart, id));
                    maxExplicitId = Math.max(maxExplicitId, id);
                    continue;
                } catch (NumberFormatException ignored) {
                    allIndexed = false;
                }
            } else {
                allIndexed = false;
            }
            sequential.add(trimmed);
        }

        if (allIndexed && !indexedEntries.isEmpty()) {
            String[] table = new String[maxExplicitId + 1];
            for (Map.Entry<String, Integer> entry : indexedEntries) {
                table[entry.getValue()] = entry.getKey();
            }
            return new TokenVocabulary(table);
        }
        return new TokenVocabulary(sequential.toArray(String[]::new));
    }

    public int size() {
        return idToToken.length;
    }

    public int blankId() {
        return blankId;
    }

    public int sosId() {
        return sosId;
    }

    public int eosId() {
        return eosId;
    }

    public String tokenAt(int id) {
        if (id < 0 || id >= idToToken.length) {
            return "<unk>";
        }
        String tok = idToToken[id];
        return tok == null ? "<unk>" : tok;
    }

    private static int findId(String[] tokens, String target, int fallback) {
        for (int i = 0; i < tokens.length; i++) {
            if (target.equals(tokens[i])) {
                return i;
            }
        }
        return fallback;
    }
}
