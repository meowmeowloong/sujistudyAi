package com.sujistudy.extract;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocxDocumentExtractorTest {

    @Test
    void extractsHeadingsParagraphsAndTablesInDocumentOrder() throws IOException {
        byte[] docx = buildDocx();

        DocumentExtractor.Extraction extraction = new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(docx));

        List<ExtractedBlock> blocks = extraction.blocks();
        assertThat(blocks).hasSize(4);
        assertThat(blocks.get(0).blockType()).isEqualTo("TITLE");
        assertThat(blocks.get(0).text()).isEqualTo("第一章 概述");
        assertThat(blocks.get(1).blockType()).isEqualTo("PARAGRAPH");
        assertThat(blocks.get(1).text()).isEqualTo("正文内容");
        assertThat(blocks.get(2).blockType()).isEqualTo("TABLE");
        assertThat(blocks.get(2).text()).isEqualTo("甲\t乙\n丙\t丁");
        assertThat(blocks.get(3).blockType()).isEqualTo("PARAGRAPH");
        assertThat(blocks).extracting(ExtractedBlock::blockIndex).containsExactly(0, 1, 2, 3);
        assertThat(blocks).allSatisfy(block -> assertThat(block.slideNo()).isNull());
        assertThat(blocks.get(0).pageNo()).isEqualTo(1);
        assertThat(blocks.get(3).pageNo()).isEqualTo(2);
        assertThat(extraction.pageCount()).isEqualTo(2);
    }

    @Test
    void treatsNumericStyleIdAsHeading() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XWPFDocument document = new XWPFDocument()) {
            XWPFParagraph heading = document.createParagraph();
            heading.setStyle("1");
            heading.createRun().setText("第一章 概述");
            document.write(bytes);
        }

        DocumentExtractor.Extraction extraction = new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(bytes.toByteArray()));

        assertThat(extraction.blocks()).hasSize(1);
        assertThat(extraction.blocks().get(0).blockType()).isEqualTo("TITLE");
        assertThat(extraction.blocks().get(0).text()).isEqualTo("第一章 概述");
    }

    @Test
    void treatsOutlineLevelAsHeading() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XWPFDocument document = new XWPFDocument()) {
            XWPFParagraph heading = document.createParagraph();
            heading.createRun().setText("第一章 概述");
            if (heading.getCTP().getPPr() == null) {
                heading.getCTP().addNewPPr();
            }
            heading.getCTP().getPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ONE);
            document.write(bytes);
        }

        DocumentExtractor.Extraction extraction = new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(bytes.toByteArray()));

        assertThat(extraction.blocks()).hasSize(1);
        assertThat(extraction.blocks().get(0).blockType()).isEqualTo("TITLE");
        assertThat(extraction.blocks().get(0).text()).isEqualTo("第一章 概述");
    }

    @Test
    void rejectsDocxWithoutText() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XWPFDocument document = new XWPFDocument()) {
            document.write(bytes);
        }

        assertThatThrownBy(() -> new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(bytes.toByteArray())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未从文档中提取到文本");
    }

    @Test
    void keepsNestedTableCellText() throws IOException {
        String documentXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:tbl>
                      <w:tr>
                        <w:tc>
                          <w:p><w:r><w:t>外层单元格文本</w:t></w:r></w:p>
                          <w:tbl>
                            <w:tr>
                              <w:tc><w:p><w:r><w:t>内层甲</w:t></w:r></w:p></w:tc>
                              <w:tc><w:p><w:r><w:t>内层乙</w:t></w:r></w:p></w:tc>
                            </w:tr>
                          </w:tbl>
                          <w:p><w:r><w:t>尾部段落</w:t></w:r></w:p>
                        </w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """;

        DocumentExtractor.Extraction extraction = new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(docxWithDocumentXml(documentXml)));

        assertThat(extraction.blocks()).hasSize(1);
        ExtractedBlock table = extraction.blocks().get(0);
        assertThat(table.blockType()).isEqualTo("TABLE");
        assertThat(table.text())
                .startsWith("外层单元格文本\n")
                .endsWith("尾部段落")
                .contains("内层甲");
    }

    @Test
    void keepsVmlTextboxTextWithoutPhoneticParentheses() throws IOException {
        String documentXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                            xmlns:v="urn:schemas-microsoft-com:vml">
                  <w:body>
                    <w:p>
                      <w:r>
                        <w:pict>
                          <v:shape id="文本框1" style="width:200pt;height:60pt">
                            <v:textbox>
                              <w:txbxContent>
                                <w:p><w:r><w:t>这是文本框里的内容，不该丢。</w:t></w:r></w:p>
                              </w:txbxContent>
                            </v:textbox>
                          </v:shape>
                        </w:pict>
                      </w:r>
                    </w:p>
                  </w:body>
                </w:document>
                """;

        DocumentExtractor.Extraction extraction = new DocxDocumentExtractor()
                .extractWithPageCount(new ByteArrayInputStream(docxWithDocumentXml(documentXml)));

        assertThat(extraction.blocks()).hasSize(1);
        String text = extraction.blocks().get(0).text();
        assertThat(text).isEqualTo("这是文本框里的内容，不该丢。");
        assertThat(text).doesNotContain("(").doesNotContain(")");
    }

    private static byte[] docxWithDocumentXml(String documentXml) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            putEntry(zip, "[Content_Types].xml", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                      <Default Extension="xml" ContentType="application/xml"/>
                      <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                    </Types>
                    """);
            putEntry(zip, "_rels/.rels", """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                    </Relationships>
                    """);
            putEntry(zip, "word/document.xml", documentXml);
        }
        return bytes.toByteArray();
    }

    private static void putEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static byte[] buildDocx() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (XWPFDocument document = new XWPFDocument()) {
            XWPFParagraph heading = document.createParagraph();
            heading.setStyle("Heading1");
            heading.createRun().setText("第一章 概述");

            document.createParagraph().createRun().setText("正文内容");

            XWPFTable table = document.createTable(2, 2);
            fillRow(table.getRow(0), "甲", "乙");
            fillRow(table.getRow(1), "丙", "丁");

            document.createParagraph().createRun().setText("丁".repeat(1200));

            document.write(bytes);
        }
        return bytes.toByteArray();
    }

    private static void fillRow(XWPFTableRow row, String left, String right) {
        row.getCell(0).setText(left);
        row.getCell(1).setText(right);
    }
}
