package com.sujistudy.extract;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Component
public class PdfDocumentExtractor implements DocumentExtractor {

    @Override
    public Extraction extractWithPageCount(InputStream in) {
        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(in);
             PDDocument document = Loader.loadPDF(source)) {
            List<ExtractedBlock> blocks = new ArrayList<>();
            StringWriter pageText = new StringWriter();
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void endPage(PDPage page) {
                    for (String line : pageText.toString().split("\\R")) {
                        if (!line.isBlank()) {
                            blocks.add(new ExtractedBlock("PARAGRAPH", getCurrentPageNo(), null,
                                    blocks.size(), TextNormalizer.normalize(line.strip())));
                        }
                    }
                    pageText.getBuffer().setLength(0);
                }
            };
            stripper.writeText(document, pageText);
            return new Extraction(blocks, document.getNumberOfPages());
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法抽取 PDF，请检查文件是否有效且可读取", exception);
        }
    }

    public Map<Integer, String> extractPageTexts(InputStream in) {
        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(in);
             PDDocument document = Loader.loadPDF(source)) {
            Map<Integer, String> pageTexts = new TreeMap<>();
            int pageCount = document.getNumberOfPages();
            for (int pageNo = 1; pageNo <= pageCount; pageNo++) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(pageNo);
                stripper.setEndPage(pageNo);
                String text = stripper.getText(document);
                pageTexts.put(pageNo, TextNormalizer.normalize(text == null ? "" : text.strip()));
            }
            return pageTexts;
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法抽取 PDF，请检查文件是否有效且可读取", exception);
        }
    }
}
