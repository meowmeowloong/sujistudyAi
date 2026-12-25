package com.sujistudy.extract;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PageRangeParser {

    public static final int MAX_SPEC_LENGTH = 200;
    private static final String ALL = "ALL";
    private static final Pattern SEGMENT = Pattern.compile("^([0-9]+)(?:\\s*-\\s*([0-9]+))?$");

    private PageRangeParser() {
    }

    public static String normalizeAndValidateSyntax(String rawSpec) {
        if (rawSpec == null) {
            return null;
        }
        String trimmed = rawSpec.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_SPEC_LENGTH) {
            throw new IllegalArgumentException("识别页码不能超过 " + MAX_SPEC_LENGTH + " 个字符");
        }
        if (ALL.equalsIgnoreCase(trimmed)) {
            return null;
        }
        List<Range> ranges = parseRanges(trimmed);
        return format(ranges);
    }

    public static List<Integer> parse(String spec, int totalPages, boolean strict) {
        String normalized = normalizeAndValidateSyntax(spec);
        if (normalized == null) {
            if (totalPages <= 0) {
                return List.of();
            }
            List<Integer> pages = new ArrayList<>(totalPages);
            for (int page = 1; page <= totalPages; page++) {
                pages.add(page);
            }
            return pages;
        }
        List<Range> ranges = parseRanges(normalized);
        if (totalPages <= 0) {
            throw new IllegalArgumentException("识别页码超出文档总页数（共 " + Math.max(0, totalPages) + " 页）");
        }
        TreeSet<Integer> pages = new TreeSet<>();
        for (Range range : ranges) {
            if (strict) {
                if (range.start() < 1 || range.end() > totalPages) {
                    throw new IllegalArgumentException("识别页码超出文档总页数（共 " + totalPages + " 页）");
                }
                addRange(pages, range.start(), range.end());
            } else {
                if (range.start() > totalPages) {
                    continue;
                }
                addRange(pages, range.start(), Math.min(range.end(), totalPages));
            }
        }
        if (pages.isEmpty()) {
            throw new IllegalArgumentException("识别页码超出文档总页数（共 " + totalPages + " 页）");
        }
        return List.copyOf(pages);
    }

    private static void addRange(TreeSet<Integer> pages, int start, int end) {
        for (int page = start; page <= end; page++) {
            pages.add(page);
        }
    }

    private static List<Range> parseRanges(String spec) {
        String normalized = spec.replace('，', ',')
                .replace('－', '-')
                .replace('–', '-')
                .replace('—', '-')
                .replace('−', '-');
        String[] segments = normalized.split(",", -1);
        List<Range> ranges = new ArrayList<>();
        for (String rawSegment : segments) {
            String segment = rawSegment.strip();
            if (segment.isEmpty()) {
                throw new IllegalArgumentException("识别页码格式无效：存在空页段");
            }
            Matcher matcher = SEGMENT.matcher(segment);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("识别页码格式无效：" + rawSegment.strip());
            }
            int start = parsePageNumber(matcher.group(1), rawSegment);
            int end = matcher.group(2) == null ? start : parsePageNumber(matcher.group(2), rawSegment);
            if (start > end) {
                throw new IllegalArgumentException("识别页码范围无效：起始页不能大于结束页");
            }
            ranges.add(new Range(start, end));
        }
        return merge(ranges);
    }

    private static int parsePageNumber(String value, String rawSegment) {
        long number;
        try {
            number = Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("识别页码格式无效：" + rawSegment.strip());
        }
        if (number <= 0) {
            throw new IllegalArgumentException("识别页码必须是正整数：" + rawSegment.strip());
        }
        if (number > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("识别页码过大：" + rawSegment.strip());
        }
        return (int) number;
    }

    private static List<Range> merge(List<Range> ranges) {
        List<Range> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparingInt(Range::start).thenComparingInt(Range::end));
        List<Range> merged = new ArrayList<>();
        for (Range range : sorted) {
            if (merged.isEmpty()) {
                merged.add(range);
                continue;
            }
            Range last = merged.get(merged.size() - 1);
            if ((long) range.start() <= (long) last.end() + 1) {
                if (range.end() > last.end()) {
                    merged.set(merged.size() - 1, new Range(last.start(), range.end()));
                }
            } else {
                merged.add(range);
            }
        }
        return merged;
    }

    private static String format(List<Range> ranges) {
        StringBuilder builder = new StringBuilder();
        for (Range range : ranges) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            if (range.start() == range.end()) {
                builder.append(range.start());
            } else {
                builder.append(range.start()).append('-').append(range.end());
            }
        }
        return builder.toString();
    }

    private record Range(int start, int end) {
    }
}
