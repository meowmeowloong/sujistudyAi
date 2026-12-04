package com.sujistudy.extract;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DocxPaginationTest {

    @Test
    void keepsShortParagraphsOnOnePage() {
        List<DocxPagination.Page> pages = DocxPagination.paginate(List.of("第一段", "第二段", "第三段"));

        assertThat(pages).hasSize(1);
        assertThat(pages.get(0).pageNo()).isEqualTo(1);
        assertThat(pages.get(0).paragraphs()).containsExactly("第一段", "第二段", "第三段");
    }

    @Test
    void startsANewPageWhenBudgetIsExceeded() {
        String block = "甲".repeat(600);
        List<DocxPagination.Page> pages = DocxPagination.paginate(List.of(block, block));

        assertThat(pages).hasSize(2);
        assertThat(pages.get(0).pageNo()).isEqualTo(1);
        assertThat(pages.get(1).pageNo()).isEqualTo(2);
        assertThat(pages.get(0).paragraphs()).containsExactly(block);
        assertThat(pages.get(1).paragraphs()).containsExactly(block);
    }

    @Test
    void doesNotSplitParagraphAcrossPages() {
        String first = "乙".repeat(900);
        String second = "丙".repeat(300);
        List<DocxPagination.Page> pages = DocxPagination.paginate(List.of(first, second));

        assertThat(pages).hasSize(2);
        assertThat(pages.get(0).paragraphs()).containsExactly(first);
        assertThat(pages.get(1).paragraphs()).containsExactly(second);
    }

    @Test
    void putsOverlongParagraphOnItsOwnPage() {
        String overlong = "丁".repeat(DocxPagination.MAX_PAGE_CHARS + 1);
        List<DocxPagination.Page> pages = DocxPagination.paginate(List.of("短段", overlong, "尾段"));

        assertThat(pages).hasSize(3);
        assertThat(pages.get(1).paragraphs()).containsExactly(overlong);
        assertThat(pages.get(0).paragraphs()).containsExactly("短段");
        assertThat(pages.get(2).paragraphs()).containsExactly("尾段");
    }

    @Test
    void skipsBlankParagraphs() {
        List<String> paragraphs = new ArrayList<>();
        paragraphs.add("正文");
        paragraphs.add("");
        paragraphs.add("   ");
        paragraphs.add(null);

        List<DocxPagination.Page> pages = DocxPagination.paginate(paragraphs);

        assertThat(pages).hasSize(1);
        assertThat(pages.get(0).paragraphs()).containsExactly("正文");
    }

    @Test
    void returnsEmptyListForEmptyInput() {
        assertThat(DocxPagination.paginate(List.of())).isEmpty();
    }
}
