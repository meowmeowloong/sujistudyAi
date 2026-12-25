package com.sujistudy.assistant;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AssistantStreamParser {
    static final String MARKER = "<<<CITATIONS>>>";
    private static final Pattern JSON_FENCE = Pattern.compile("```(?:json)?\\s*(.*?)\\s*```", Pattern.DOTALL);
    private static final Pattern DSML_TAG = Pattern.compile(
            "<\\s*(/?)\\s*[|\\uFF5C][\\s|\\uFF5C]*DSML[\\s|\\uFF5C]*[|\\uFF5C][\\s|\\uFF5C]*"
                    + "([A-Za-z_][A-Za-z0-9_:-]*)([^>]*?)(/?)\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DSML_PREFIX = Pattern.compile(
            "^<\\s*/?(?:\\s*[|\\uFF5C]+(?:\\s*(?:D(?:S(?:M(?:L[^>]*)?)?)?)?)?)?$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DSML_OPEN_TAIL = Pattern.compile(
            "<\\s*/?\\s*[|\\uFF5C][\\s|\\uFF5C]*DSML[^\\u0000]*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private final StringBuilder answer = new StringBuilder();
    private final StringBuilder citations = new StringBuilder();
    private String pending = "";
    private boolean hasMarker;
    private String dsmlRootTag;
    private int dsmlDepth;

    String accept(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return "";
        }
        if (hasMarker) {
            citations.append(chunk);
            return "";
        }
        String buffered = pending + chunk;
        pending = "";
        StringBuilder emitted = new StringBuilder();
        int cursor = 0;

        while (cursor < buffered.length()) {
            if (dsmlDepth > 0) {
                Matcher matcher = DSML_TAG.matcher(buffered);
                matcher.region(cursor, buffered.length());
                if (!matcher.find()) {
                    pending = tailForDsml(buffered.substring(cursor));
                    break;
                }
                boolean closing = !matcher.group(1).isEmpty();
                String tagName = matcher.group(2).toLowerCase(Locale.ROOT);
                boolean selfClosing = !matcher.group(4).isEmpty();
                if (tagName.equals(dsmlRootTag)) {
                    if (closing) {
                        dsmlDepth--;
                        if (dsmlDepth == 0) {
                            dsmlRootTag = null;
                        }
                    } else if (!selfClosing) {
                        dsmlDepth++;
                    }
                }
                cursor = matcher.end();
                if (dsmlDepth == 0) {
                    while (cursor < buffered.length()
                            && (buffered.charAt(cursor) == '\n' || buffered.charAt(cursor) == '\r')) {
                        cursor++;
                    }
                }
                continue;
            }

            int markerStart = buffered.indexOf(MARKER, cursor);
            Matcher matcher = DSML_TAG.matcher(buffered);
            matcher.region(cursor, buffered.length());
            boolean foundTag = matcher.find();
            int tagStart = foundTag ? matcher.start() : -1;

            if (markerStart >= 0 && (!foundTag || markerStart < tagStart)) {
                String safeText = buffered.substring(cursor, markerStart);
                appendVisible(emitted, safeText);
                citations.append(buffered, markerStart + MARKER.length(), buffered.length());
                hasMarker = true;
                return emitted.toString();
            }

            if (foundTag) {
                appendVisible(emitted, buffered.substring(cursor, tagStart));
                boolean closing = !matcher.group(1).isEmpty();
                String tagName = matcher.group(2).toLowerCase(Locale.ROOT);
                boolean selfClosing = !matcher.group(4).isEmpty();
                if (!closing && !selfClosing) {
                    dsmlRootTag = tagName;
                    dsmlDepth = 1;
                }
                cursor = matcher.end();
                if (dsmlDepth == 0) {
                    while (cursor < buffered.length()
                            && (buffered.charAt(cursor) == '\n' || buffered.charAt(cursor) == '\r')) {
                        cursor++;
                    }
                }
                continue;
            }

            String remaining = buffered.substring(cursor);
            int holdFrom = findHoldStart(remaining);
            if (holdFrom >= 0) {
                appendVisible(emitted, remaining.substring(0, holdFrom));
                pending = remaining.substring(holdFrom);
            } else {
                appendVisible(emitted, remaining);
            }
            break;
        }
        return emitted.toString();
    }

    private void appendVisible(StringBuilder emitted, String text) {
        if (text.isEmpty()) {
            return;
        }
        answer.append(text);
        emitted.append(text);
    }

    private static int findHoldStart(String remaining) {
        int holdFrom = -1;
        int maxMarkerPrefix = Math.min(remaining.length(), MARKER.length() - 1);
        for (int len = maxMarkerPrefix; len > 0; len--) {
            if (remaining.regionMatches(remaining.length() - len, MARKER, 0, len)) {
                holdFrom = remaining.length() - len;
                break;
            }
        }
        int angle = remaining.lastIndexOf('<');
        if (angle >= 0 && DSML_PREFIX.matcher(remaining.substring(angle)).matches()) {
            holdFrom = holdFrom < 0 ? angle : Math.min(holdFrom, angle);
        }
        return holdFrom;
    }

    private static String tailForDsml(String remaining) {
        int angle = remaining.lastIndexOf('<');
        return angle >= 0 ? remaining.substring(angle) : "";
    }

    ParsedResult finish() {
        String citationJson = citations.toString().strip();
        var fence = JSON_FENCE.matcher(citationJson);
        if (fence.matches()) {
            citationJson = fence.group(1).strip();
        }
        String trailing = (dsmlDepth > 0 || isIncompleteDsml(pending)) ? "" : pending;
        return new ParsedResult((answer.toString() + trailing).strip(), citationJson, hasMarker);
    }

    private static boolean isIncompleteDsml(String value) {
        return value != null && !value.isEmpty() && DSML_OPEN_TAIL.matcher(value).find();
    }

    static String stripToolMarkup(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        if (text.indexOf("DSML") < 0 && text.indexOf("dsml") < 0) {
            return text;
        }
        StringBuilder cleaned = new StringBuilder(text.length());
        int cursor = 0;
        String rootTag = null;
        int depth = 0;
        Matcher matcher = DSML_TAG.matcher(text);

        while (cursor < text.length()) {
            if (!matcher.find(cursor)) {
                if (depth == 0) {
                    String tail = text.substring(cursor);
                    cleaned.append(DSML_OPEN_TAIL.matcher(tail).replaceFirst(""));
                }
                break;
            }
            if (depth == 0) {
                cleaned.append(text, cursor, matcher.start());
            }
            boolean closing = !matcher.group(1).isEmpty();
            String tagName = matcher.group(2).toLowerCase(Locale.ROOT);
            boolean selfClosing = !matcher.group(4).isEmpty();
            if (depth == 0) {
                if (!closing && !selfClosing) {
                    rootTag = tagName;
                    depth = 1;
                }
            } else if (tagName.equals(rootTag)) {
                if (closing) {
                    depth--;
                    if (depth == 0) {
                        rootTag = null;
                    }
                } else if (!selfClosing) {
                    depth++;
                }
            }
            cursor = matcher.end();
        }
        return cleaned.toString().strip();
    }

    record ParsedResult(String answer, String citationsJson, boolean hasMarker) {
    }
}
