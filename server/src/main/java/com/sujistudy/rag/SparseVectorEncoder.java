package com.sujistudy.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public final class SparseVectorEncoder {

    private static final int HASH_SPACE = 0x7fffffff;

    public static SparseVector encode(String text) {
        if (text == null || text.isBlank()) {
            return SparseVector.empty();
        }
        Map<String, Integer> termCounts = new TreeMap<>();
        String normalized = text.toLowerCase(Locale.ROOT);
        List<Integer> chinese = new ArrayList<>();
        StringBuilder latin = new StringBuilder();
        for (int offset = 0; offset < normalized.length();) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (isChinese(codePoint)) {
                flushLatin(latin, termCounts);
                chinese.add(codePoint);
            } else {
                flushChinese(chinese, termCounts);
                if (isLatinOrDigit(codePoint)) {
                    latin.appendCodePoint(codePoint);
                } else {
                    flushLatin(latin, termCounts);
                }
            }
        }
        flushChinese(chinese, termCounts);
        flushLatin(latin, termCounts);
        if (termCounts.isEmpty()) {
            return SparseVector.empty();
        }

        Map<Integer, Double> weighted = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : termCounts.entrySet()) {
            weighted.merge(indexFor(entry.getKey()), (double) entry.getValue(), Double::sum);
        }
        double squaredNorm = 0.0;
        for (double weight : weighted.values()) {
            squaredNorm += weight * weight;
        }
        double norm = Math.sqrt(squaredNorm);
        List<Integer> indices = new ArrayList<>(weighted.size());
        List<Float> values = new ArrayList<>(weighted.size());
        for (Map.Entry<Integer, Double> entry : weighted.entrySet()) {
            indices.add(entry.getKey());
            values.add((float) (entry.getValue() / norm));
        }
        return new SparseVector(indices, values);
    }

    static int indexFor(String term) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < term.length(); i++) {
            hash ^= term.charAt(i);
            hash *= 0x01000193;
        }
        return hash & HASH_SPACE;
    }

    private static void flushChinese(List<Integer> chinese, Map<String, Integer> counts) {
        if (chinese.isEmpty()) {
            return;
        }
        for (int i = 0; i < chinese.size(); i++) {
            counts.merge("c:" + new String(Character.toChars(chinese.get(i))), 1, Integer::sum);
            if (i + 1 < chinese.size()) {
                counts.merge("b:" + new String(Character.toChars(chinese.get(i)))
                        + new String(Character.toChars(chinese.get(i + 1))), 1, Integer::sum);
            }
        }
        chinese.clear();
    }

    private static void flushLatin(StringBuilder latin, Map<String, Integer> counts) {
        if (!latin.isEmpty()) {
            counts.merge("w:" + latin, 1, Integer::sum);
            latin.setLength(0);
        }
    }

    private static boolean isChinese(int codePoint) {
        return (codePoint >= 0x4e00 && codePoint <= 0x9fff)
                || (codePoint >= 0x3400 && codePoint <= 0x4dbf)
                || (codePoint >= 0xf900 && codePoint <= 0xfaff)
                || (codePoint >= 0x20000 && codePoint <= 0x2a6df);
    }

    private static boolean isLatinOrDigit(int codePoint) {
        return (codePoint >= 'a' && codePoint <= 'z') || (codePoint >= '0' && codePoint <= '9');
    }
}
