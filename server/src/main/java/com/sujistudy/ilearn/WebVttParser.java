package com.sujistudy.ilearn;

import com.sujistudy.asr.AsrSegment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 标准 WebVTT 字幕解析器。
 */
public final class WebVttParser {

    private static final Pattern TIMESTAMP = Pattern.compile(
            "^(?:(\\d+):)?(\\d{1,2}):(\\d{2})(?:[.,](\\d{1,3}))?$");
    private static final Pattern INLINE_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    private WebVttParser() {
    }

    public static List<AsrSegment> parse(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        String normalized = content;
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        normalized = normalized.replace("\r\n", "\n").replace('\r', '\n');

        String[] lines = normalized.split("\n", -1);
        List<AsrSegment> segments = new ArrayList<>();
        int index = 0;
        while (index < lines.length) {
            while (index < lines.length && lines[index].isBlank()) {
                index++;
            }
            if (index >= lines.length) {
                break;
            }

            List<String> block = new ArrayList<>();
            while (index < lines.length && !lines[index].isBlank()) {
                block.add(lines[index]);
                index++;
            }
            parseBlock(block, segments);
        }

        segments.sort(Comparator.comparingLong(AsrSegment::startMs).thenComparingLong(AsrSegment::endMs));
        return segments;
    }

    private static void parseBlock(List<String> block, List<AsrSegment> segments) {
        if (block.isEmpty()) {
            return;
        }
        String first = block.get(0).strip();
        if (isMetadataHeader(first)) {
            return;
        }

        int timingLineIndex = -1;
        for (int i = 0; i < Math.min(block.size(), 2); i++) {
            if (block.get(i).contains("-->")) {
                timingLineIndex = i;
                break;
            }
        }
        if (timingLineIndex < 0) {
            return;
        }

        long[] range = parseTimingLine(block.get(timingLineIndex));
        if (range == null || range[0] < 0 || range[1] <= range[0]) {
            return;
        }

        StringBuilder payload = new StringBuilder();
        for (int i = timingLineIndex + 1; i < block.size(); i++) {
            String line = block.get(i).strip();
            if (!line.isEmpty()) {
                if (!payload.isEmpty()) {
                    payload.append(' ');
                }
                payload.append(line);
            }
        }
        String text = cleanText(payload.toString());
        if (text.isEmpty()) {
            return;
        }
        segments.add(new AsrSegment(range[0], range[1], text, null));
    }

    private static boolean isMetadataHeader(String line) {
        return line.equals("WEBVTT") || line.startsWith("WEBVTT ") || line.startsWith("WEBVTT\t")
                || line.equals("NOTE") || line.startsWith("NOTE ") || line.startsWith("NOTE\t")
                || line.equals("STYLE") || line.startsWith("STYLE ") || line.startsWith("STYLE\t")
                || line.equals("REGION") || line.startsWith("REGION ") || line.startsWith("REGION\t");
    }

    private static long[] parseTimingLine(String line) {
        int arrow = line.indexOf("-->");
        if (arrow < 0) {
            return null;
        }
        String startPart = line.substring(0, arrow).strip();
        String afterArrow = line.substring(arrow + 3).strip();
        if (startPart.isEmpty() || afterArrow.isEmpty()) {
            return null;
        }
        int spaceIndex = -1;
        for (int i = 0; i < afterArrow.length(); i++) {
            if (Character.isWhitespace(afterArrow.charAt(i))) {
                spaceIndex = i;
                break;
            }
        }
        String endPart = spaceIndex < 0 ? afterArrow : afterArrow.substring(0, spaceIndex);
        long startMs = parseTimestampMs(startPart);
        long endMs = parseTimestampMs(endPart);
        if (startMs < 0 || endMs < 0) {
            return null;
        }
        return new long[]{startMs, endMs};
    }

    static long parseTimestampMs(String token) {
        Matcher matcher = TIMESTAMP.matcher(token);
        if (!matcher.matches()) {
            return -1L;
        }
        String hoursGroup = matcher.group(1);
        long hours;
        long minutes;
        long seconds;
        try {
            hours = hoursGroup == null ? 0L : Long.parseLong(hoursGroup);
            minutes = Long.parseLong(matcher.group(2));
            seconds = Long.parseLong(matcher.group(3));
        } catch (NumberFormatException exception) {
            return -1L;
        }
        if (seconds >= 60 || (hoursGroup != null && minutes >= 60)) {
            return -1L;
        }
        String millisGroup = matcher.group(4);
        long millis = 0L;
        if (millisGroup != null) {
            if (millisGroup.length() == 1) {
                millis = Long.parseLong(millisGroup) * 100L;
            } else if (millisGroup.length() == 2) {
                millis = Long.parseLong(millisGroup) * 10L;
            } else {
                millis = Long.parseLong(millisGroup);
            }
        }
        try {
            long totalMinutes = Math.addExact(Math.multiplyExact(hours, 60L), minutes);
            long totalSeconds = Math.addExact(Math.multiplyExact(totalMinutes, 60L), seconds);
            return Math.addExact(Math.multiplyExact(totalSeconds, 1000L), millis);
        } catch (ArithmeticException exception) {
            return -1L;
        }
    }

    private static String cleanText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String stripped = INLINE_TAG.matcher(raw).replaceAll("");
        String decoded = stripped
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&");
        return MULTI_SPACE.matcher(decoded).replaceAll(" ").strip();
    }
}
