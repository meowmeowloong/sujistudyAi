package com.sujistudy.extract;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PdfDocumentExtractorTest {

    @Test
    void extractsTextFromBothPages() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PDDocument document = new PDDocument()) {
            addPage(document, "First page");
            addPage(document, "Second page");
            document.save(bytes);
        }

        List<ExtractedBlock> blocks = new PdfDocumentExtractor().extract(
                new ByteArrayInputStream(bytes.toByteArray()));

        assertThat(blocks).hasSizeGreaterThanOrEqualTo(2);
        assertThat(blocks).extracting(ExtractedBlock::pageNo).contains(1, 2);
        assertThat(blocks).extracting(ExtractedBlock::text).contains("First page", "Second page");
    }

    private void addPage(PDDocument document, String text) throws IOException {
        PDPage page = new PDPage();
        document.addPage(page);
        try (PDPageContentStream content = new PDPageContentStream(document, page)) {
            content.beginText();
            content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
            content.newLineAtOffset(50, 700);
            content.showText(text);
            content.endText();
        }
    }
}
