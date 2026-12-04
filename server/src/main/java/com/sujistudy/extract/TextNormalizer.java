package com.sujistudy.extract;

import java.text.Normalizer;

public final class TextNormalizer {
    private TextNormalizer() {
    }

    public static String normalize(String text) {
        if (text == null) {
            return null;
        }

        StringBuilder result = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x2E80 && ch <= 0x2FFF) {
                String normalized = Normalizer.normalize(String.valueOf(ch), Normalizer.Form.NFKC);
                if (normalized.length() == 1) {
                    ch = normalized.charAt(0);
                }
            }
            result.append(ch);
        }
        for (int i = 1; i < result.length() - 1; i++) {
            if (result.charAt(i) == '.'
                    && Character.UnicodeScript.of(result.codePointBefore(i)) == Character.UnicodeScript.HAN
                    && Character.UnicodeScript.of(result.codePointAt(i + 1)) == Character.UnicodeScript.HAN) {
                result.setCharAt(i, '。');
            }
        }
        return result.toString();
    }
}
