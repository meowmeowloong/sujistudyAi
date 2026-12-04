package com.sujistudy.extract;

import java.util.ArrayList;
import java.util.List;

public final class DocxPagination {

    public static final int MAX_PAGE_CHARS = 1000;

    private DocxPagination() {
    }

    public static List<Page> paginate(List<String> paragraphs) {
        List<Page> pages = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int currentChars = 0;
        for (String paragraph : paragraphs) {
            if (paragraph == null || paragraph.isBlank()) {
                continue;
            }
            if (paragraph.length() > MAX_PAGE_CHARS) {
                flush(pages, current);
                currentChars = 0;
                pages.add(new Page(pages.size() + 1, List.of(paragraph)));
                continue;
            }
            if (!current.isEmpty() && currentChars + paragraph.length() > MAX_PAGE_CHARS) {
                flush(pages, current);
                currentChars = 0;
            }
            current.add(paragraph);
            currentChars += paragraph.length();
        }
        flush(pages, current);
        return pages;
    }

    private static void flush(List<Page> pages, List<String> current) {
        if (!current.isEmpty()) {
            pages.add(new Page(pages.size() + 1, List.copyOf(current)));
            current.clear();
        }
    }

    public record Page(int pageNo, List<String> paragraphs) {
    }
}
