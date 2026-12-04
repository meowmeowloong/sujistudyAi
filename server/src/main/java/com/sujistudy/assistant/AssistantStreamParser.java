package com.sujistudy.assistant;

import java.util.regex.Pattern;

final class AssistantStreamParser {
    static final String MARKER = "<<<CITATIONS>>>";
    private static final Pattern JSON_FENCE = Pattern.compile("```(?:json)?\\s*(.*?)\\s*```", Pattern.DOTALL);

    private final StringBuilder answer = new StringBuilder();
    private final StringBuilder citations = new StringBuilder();
    private String pending = "";
    private boolean hasMarker;

    String accept(String chunk) {
        if (hasMarker) {
            citations.append(chunk);
            return "";
        }
        String buffered = pending + chunk;
        int markerStart = buffered.indexOf(MARKER);
        if (markerStart >= 0) {
            String safeText = buffered.substring(0, markerStart);
            answer.append(safeText);
            citations.append(buffered, markerStart + MARKER.length(), buffered.length());
            pending = "";
            hasMarker = true;
            return safeText;
        }

        int suffixLength = Math.min(buffered.length(), MARKER.length() - 1);
        while (suffixLength > 0 && !buffered.regionMatches(buffered.length() - suffixLength, MARKER, 0, suffixLength)) {
            suffixLength--;
        }
        int safeLength = buffered.length() - suffixLength;
        String safeText = buffered.substring(0, safeLength);
        answer.append(safeText);
        pending = buffered.substring(safeLength);
        return safeText;
    }

    ParsedResult finish() {
        String citationJson = citations.toString().strip();
        var fence = JSON_FENCE.matcher(citationJson);
        if (fence.matches()) {
            citationJson = fence.group(1).strip();
        }
        return new ParsedResult((answer.toString() + pending).strip(), citationJson, hasMarker);
    }

    record ParsedResult(String answer, String citationsJson, boolean hasMarker) {
    }
}
