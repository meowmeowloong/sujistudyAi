package com.sujistudy.extract;

import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.IRunElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFSDT;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.xmlbeans.XmlCursor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDecimalNumber;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

@Component
public class DocxDocumentExtractor implements DocumentExtractor {

    private static final String TEXTBOX_PARAGRAPH_PATH =
            "declare namespace w='http://schemas.openxmlformats.org/wordprocessingml/2006/main' "
                    + ".//w:txbxContent//w:p";

    @Override
    public Extraction extractWithPageCount(InputStream in) {
        try (XWPFDocument document = new XWPFDocument(in)) {
            List<String> texts = new ArrayList<>();
            List<String> types = new ArrayList<>();
            for (IBodyElement element : document.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    String text = TextNormalizer.normalize(paragraphText(paragraph).strip());
                    if (!text.isEmpty()) {
                        texts.add(text);
                        types.add(isHeading(paragraph) ? "TITLE" : "PARAGRAPH");
                    }
                } else if (element instanceof XWPFTable table) {
                    String text = tableText(table);
                    if (!text.isEmpty()) {
                        texts.add(text);
                        types.add("TABLE");
                    }
                }
            }

            if (texts.isEmpty()) {
                throw new IllegalArgumentException("未从文档中提取到文本，请检查扫描件或加密文件");
            }
            List<DocxPagination.Page> pages = DocxPagination.paginate(texts);
            List<ExtractedBlock> blocks = new ArrayList<>();
            int cursor = 0;
            for (DocxPagination.Page page : pages) {
                for (String text : page.paragraphs()) {
                    blocks.add(new ExtractedBlock(types.get(cursor), page.pageNo(), null,
                            blocks.size(), text));
                    cursor++;
                }
            }
            return new Extraction(blocks, pages.size());
        } catch (IOException | POIXMLException exception) {
            throw new IllegalArgumentException("无法抽取 DOCX，请检查文件是否有效且可读取", exception);
        }
    }

    private static boolean isHeading(XWPFParagraph paragraph) {
        String style = paragraph.getStyle();
        if (style != null && (style.contains("Heading") || style.contains("标题"))) {
            return true;
        }
        String styleId = paragraph.getStyleID();
        if (styleId != null && (styleId.startsWith("Heading") || styleId.matches("[1-9]"))) {
            return true;
        }
        return hasOutlineLevel(paragraph);
    }

    private static boolean hasOutlineLevel(XWPFParagraph paragraph) {
        CTPPr properties = paragraph.getCTP().getPPr();
        if (properties == null || !properties.isSetOutlineLvl()) {
            return false;
        }
        CTDecimalNumber outlineLvl = properties.getOutlineLvl();
        if (outlineLvl == null || outlineLvl.getVal() == null) {
            return false;
        }
        return outlineLvl.getVal().intValue() < 9;
    }

    private static String tableText(XWPFTable table) {
        List<String> lines = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                cells.add(cellText(cell));
            }
            lines.add(String.join("\t", cells));
        }
        return TextNormalizer.normalize(String.join("\n", lines).strip());
    }

    private static String cellText(XWPFTableCell cell) {
        List<String> parts = new ArrayList<>();
        for (IBodyElement element : cell.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                addNonBlank(parts, paragraphText(paragraph));
            } else if (element instanceof XWPFTable table) {
                addNonBlank(parts, tableText(table));
            }
        }
        return String.join("\n", parts);
    }

    private static String paragraphText(XWPFParagraph paragraph) {
        StringBuilder body = new StringBuilder();
        for (IRunElement run : paragraph.getIRuns()) {
            if (run instanceof XWPFRun textRun) {
                body.append(textRun.text());
            } else if (run instanceof XWPFSDT structured) {
                body.append(structured.getContent().getText());
            }
        }
        List<String> parts = new ArrayList<>();
        addNonBlank(parts, body.toString());
        parts.addAll(textboxParagraphs(paragraph));
        return String.join("\n", parts);
    }

    private static List<String> textboxParagraphs(XWPFParagraph paragraph) {
        List<String> texts = new ArrayList<>();
        XmlCursor cursor = paragraph.getCTP().newCursor();
        try {
            cursor.selectPath(TEXTBOX_PARAGRAPH_PATH);
            while (cursor.toNextSelection()) {
                String text = cursor.getTextValue();
                if (text != null && !text.isBlank()) {
                    texts.add(text.strip());
                }
            }
        } finally {
            cursor.close();
        }
        return texts;
    }

    private static void addNonBlank(List<String> parts, String text) {
        if (text != null && !text.isBlank()) {
            parts.add(text.strip());
        }
    }
}
