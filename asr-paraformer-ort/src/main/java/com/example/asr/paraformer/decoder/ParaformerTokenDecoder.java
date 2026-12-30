package com.example.asr.paraformer.decoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Non-autoregressive Paraformer token decoder aligned with FunASR `decode_one` + `sentence_postprocess`.
 * Important: Paraformer does NOT apply CTC duplicate-token collapsing; repeated characters (e.g. "谢谢")
 * are distinct acoustic CIF predictions and must be preserved.
 */
public final class ParaformerTokenDecoder {

    private static final Set<String> SKIPPED_SPECIAL_TOKENS = Set.of(
            "<blank>", "<s>", "</s>", "<unk>", "<OOV>", "<pad>");

    private final TokenVocabulary vocabulary;
    private final int predictorBias;

    public ParaformerTokenDecoder(TokenVocabulary vocabulary, int predictorBias) {
        this.vocabulary = Objects.requireNonNull(vocabulary, "vocabulary must not be null");
        this.predictorBias = Math.max(0, predictorBias);
    }

    public int vocabularySize() {
        return vocabulary.size();
    }

    public String decode(TokenPrediction prediction) {
        if (prediction == null) {
            return "";
        }
        int validCount = Math.min(prediction.validTokenCount(), prediction.tokenIds().length);
        if (validCount <= predictorBias) {
            return "";
        }
        int usableLimit = validCount - predictorBias;

        List<String> rawTokens = new ArrayList<>(usableLimit);
        for (int i = 0; i < prediction.tokenIds().length && rawTokens.size() < usableLimit; i++) {
            int id = prediction.tokenIds()[i];
            if (id == vocabulary.blankId() || id == vocabulary.eosId()) {
                continue;
            }
            String token = vocabulary.tokenAt(id);
            if (!SKIPPED_SPECIAL_TOKENS.contains(token)) {
                rawTokens.add(token);
            }
        }
        return sentencePostProcess(rawTokens);
    }

    /**
     * Port of FunASR `sentence_postprocess`:
     * - Joins BPE subwords ending with `@@`
     * - Removes spaces between CJK characters
     * - Inserts single spaces between English words while merging single-letter abbreviations (e.g. "a p p" -> "APP" or keeping words intact)
     */
    public static String sentencePostProcess(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return "";
        }
        List<String> cleaned = new ArrayList<>(tokens.size());
        for (String tok : tokens) {
            if (tok == null || tok.isEmpty() || SKIPPED_SPECIAL_TOKENS.contains(tok)) {
                continue;
            }
            // Support SentencePiece prefix as well
            if (tok.indexOf('\u2581') >= 0) {
                cleaned.add(tok);
            } else {
                cleaned.add(tok);
            }
        }
        if (cleaned.isEmpty()) {
            return "";
        }

        if (cleaned.stream().anyMatch(t -> t.indexOf('\u2581') >= 0)) {
            return postProcessSentencePiece(cleaned);
        }

        if (isAllChinese(cleaned)) {
            StringBuilder sb = new StringBuilder();
            for (String tok : cleaned) {
                sb.append(tok.replace(" ", ""));
            }
            return sb.toString().trim();
        }

        List<String> wordList = new ArrayList<>();
        StringBuilder bpeBuffer = new StringBuilder();
        boolean trailingAlphaSpace = false;

        for (String tok : cleaned) {
            if (!bpeBuffer.isEmpty() && !tok.contains("@@") && !isAllAlpha(tok)) {
                wordList.add(bpeBuffer.toString());
                bpeBuffer.setLength(0);
            }

            if (isAllChinese(List.of(tok))) {
                if (trailingAlphaSpace && !wordList.isEmpty()) {
                    wordList.remove(wordList.size() - 1);
                }
                wordList.add(tok.replace(" ", ""));
                trailingAlphaSpace = false;
            } else if (tok.contains("@@")) {
                bpeBuffer.append(tok.replace("@@", ""));
                trailingAlphaSpace = false;
            } else if (isAllAlpha(tok)) {
                bpeBuffer.append(tok);
                wordList.add(bpeBuffer.toString());
                wordList.add(" ");
                bpeBuffer.setLength(0);
                trailingAlphaSpace = true;
            } else {
                if (trailingAlphaSpace && !wordList.isEmpty()
                        && (!isAsciiLettersOnly(tok) || isChineseOrDigit(tok.charAt(0)))) {
                    wordList.remove(wordList.size() - 1);
                }
                wordList.add(tok);
                trailingAlphaSpace = isAsciiLettersOnly(tok) && !isChineseOrDigit(tok.charAt(tok.length() - 1));
                if (trailingAlphaSpace) {
                    wordList.add(" ");
                }
            }
        }

        if (!bpeBuffer.isEmpty()) {
            wordList.add(bpeBuffer.toString());
        }

        List<String> merged = mergeSingleLetterAbbreviations(wordList);
        StringBuilder result = new StringBuilder();
        for (String w : merged) {
            result.append(w);
        }
        return result.toString().trim();
    }

    private static String postProcessSentencePiece(List<String> tokens) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.startsWith("\u2581")) {
                if (i > 0 && !out.isEmpty()) {
                    out.append(' ');
                }
                out.append(tok.substring(1));
            } else {
                out.append(tok.replace("\u2581", " "));
            }
        }
        return out.toString().trim();
    }

    private static List<String> mergeSingleLetterAbbreviations(List<String> words) {
        List<String> result = new ArrayList<>(words.size());
        int i = 0;
        while (i < words.size()) {
            if (isSingleAsciiLetter(words.get(i))
                    && i + 2 < words.size()
                    && " ".equals(words.get(i + 1))
                    && isSingleAsciiLetter(words.get(i + 2))) {
                StringBuilder abbr = new StringBuilder();
                abbr.append(words.get(i).toUpperCase());
                int j = i + 2;
                abbr.append(words.get(j).toUpperCase());
                while (j + 2 < words.size()
                        && " ".equals(words.get(j + 1))
                        && isSingleAsciiLetter(words.get(j + 2))) {
                    j += 2;
                    abbr.append(words.get(j).toUpperCase());
                }
                result.add(abbr.toString());
                i = j + 1;
            } else {
                result.add(words.get(i));
                i++;
            }
        }
        return result;
    }

    private static boolean isSingleAsciiLetter(String s) {
        return s != null && s.length() == 1 && isAsciiAlpha(s.charAt(0));
    }

    private static boolean isAllChinese(List<String> tokens) {
        if (tokens.isEmpty()) {
            return false;
        }
        for (String raw : tokens) {
            String cur = raw.replace(" ", "");
            if (cur.isEmpty() || cur.contains("@@")) {
                return false;
            }
            for (int i = 0; i < cur.length(); i++) {
                if (!isChineseOrDigit(cur.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isAllAlpha(String token) {
        String cur = token.replace(" ", "");
        if (cur.isEmpty()) {
            return false;
        }
        for (int i = 0; i < cur.length(); i++) {
            char c = cur.charAt(i);
            if (c != '\'' && (!Character.isLetter(c) || isChineseOrDigit(c))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiLettersOnly(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!isAsciiAlpha(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiAlpha(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isChineseOrDigit(char ch) {
        return (ch >= '\u4e00' && ch <= '\u9fff') || (ch >= '0' && ch <= '9');
    }
}
