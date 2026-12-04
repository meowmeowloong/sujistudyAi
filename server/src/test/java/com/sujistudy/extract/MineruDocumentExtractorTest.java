package com.sujistudy.extract;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MineruDocumentExtractorTest {

    @Test
    void parsesPdfMiddleJsonIntoPageBlocks() throws IOException {
        String middleJson = """
                {
                  "schema": "docvortex.middle",
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "paragraph_title", "index": 0, "content": [{"type": "text", "content": "第一章"}]},
                        {"type": "text", "index": 1, "content": [{"type": "text", "content": "正文内容"}]},
                        {"type": "table", "index": 2, "content": [
                          {"type": "table_caption", "content": "表一"},
                          {"type": "table_body", "content": "<table><tr><td>甲</td><td>乙</td></tr></table>"},
                          {"type": "table_footnote", "content": "表注"}
                        ]},
                        {"type": "image", "index": 3, "content": [
                          {"type": "image_body", "image_path": "images/page_0_image_0.jpg", "content": ""}
                        ]}
                      ]
                    },
                    {
                      "page_idx": 1,
                      "blocks": [
                        {"type": "list", "index": 0, "content": [
                          {"type": "text", "content": "- 1. 第一题"},
                          {"type": "text", "content": "- A. 选项"}
                        ]}
                      ]
                    }
                  ]
                }
                """;

        DocumentExtractor.Extraction extraction = MineruDocumentExtractor.parseZip(
                zip("middle_json.json", middleJson), DocumentFormat.PDF);

        List<ExtractedBlock> blocks = extraction.blocks();
        assertThat(extraction.pageCount()).isEqualTo(2);
        assertThat(blocks).hasSize(5);
        assertThat(blocks.get(0).blockType()).isEqualTo("TITLE");
        assertThat(blocks.get(0).pageNo()).isEqualTo(1);
        assertThat(blocks.get(1).text()).isEqualTo("正文内容");
        assertThat(blocks.get(2).blockType()).isEqualTo("TABLE");
        assertThat(blocks.get(2).text()).isEqualTo("表一\n甲\t乙\n表注");
        assertThat(blocks.get(3).blockType()).isEqualTo("IMAGE");
        assertThat(blocks.get(3).text()).isEqualTo("images/page_0_image_0.jpg");
        assertThat(blocks.get(4).text()).isEqualTo("1. 第一题\nA. 选项");
        assertThat(blocks.get(4).pageNo()).isEqualTo(2);
        assertThat(blocks).allSatisfy(block -> assertThat(block.slideNo()).isNull());
        assertThat(blocks).extracting(ExtractedBlock::blockIndex).containsExactly(0, 1, 2, 3, 4);
    }

    @Test
    void parsesPptxIntoSlidesWithListBulletsRemoved() throws IOException {
        String middleJson = """
                {
                  "metadata": {"file_suffix": "pptx"},
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "paragraph_title", "index": 0, "content": [{"type": "text", "content": "计算机网络"}]},
                        {"type": "list", "index": 1, "content": [
                          {"type": "text", "content": "- 1. 以下哪个协议属于传输层？"},
                          {"type": "text", "content": "- A. IP"},
                          {"type": "text", "content": "- B. TCP"}
                        ]}
                      ]
                    }
                  ]
                }
                """;

        DocumentExtractor.Extraction extraction = MineruDocumentExtractor.parseZip(
                zip("middle_json.json", middleJson), DocumentFormat.PPTX);

        assertThat(extraction.pageCount()).isEqualTo(1);
        assertThat(extraction.blocks()).hasSize(2);
        assertThat(extraction.blocks().get(0).blockType()).isEqualTo("TITLE");
        assertThat(extraction.blocks().get(0).slideNo()).isEqualTo(1);
        assertThat(extraction.blocks().get(1).text())
                .isEqualTo("1. 以下哪个协议属于传输层？\nA. IP\nB. TCP");
        assertThat(extraction.blocks()).allSatisfy(block -> assertThat(block.pageNo()).isNull());
    }

    @Test
    void joinsAdjacentInlineTextInAParagraph() throws IOException {
        byte[] zip = zip("middle_json.json", """
                {"pages":[{"blocks":[{"type":"text","content":[
                  {"type":"text","content":"IP"},{"type":"text","content":"地址"}
                ]}]}]}
                """);

        var extraction = MineruDocumentExtractor.parseZip(zip, DocumentFormat.PDF);

        assertThat(extraction.blocks()).extracting(ExtractedBlock::text).containsExactly("IP地址");
    }

    @Test
    void putsEachTopLevelListItemOnItsOwnLine() throws IOException {
        byte[] zip = zip("middle_json.json", """
                {"pages":[{"blocks":[{"type":"list","content":[
                  {"type":"item","content":[{"type":"text","content":"- IP"},{"type":"text","content":"地址"}]},
                  {"type":"item","content":[{"type":"text","content":"- 子网"},{"type":"text","content":"掩码"}]}
                ]}]}]}
                """);

        var extraction = MineruDocumentExtractor.parseZip(zip, DocumentFormat.PDF);

        assertThat(extraction.blocks()).extracting(ExtractedBlock::text).containsExactly("IP地址\n子网掩码");
    }

    @Test
    void rejectsZipWithoutMiddleJson() throws IOException {
        byte[] zip = zip("markdown.md", "# 标题");

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> MineruDocumentExtractor.parseZip(zip, DocumentFormat.PDF));

        assertThat(exception).hasMessageContaining("middle_json.json");
    }

    @Test
    void rejectsMiddleJsonWithoutPages() throws IOException {
        byte[] zip = zip("middle_json.json", "{\"schema\":\"docvortex.middle\"}");

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> MineruDocumentExtractor.parseZip(zip, DocumentFormat.PDF));

        assertThat(exception).hasMessageContaining("pages");
    }

    @Test
    void dropsImageBlocksAndPaginatesDocxByVirtualPages() throws IOException {
        String first = "甲".repeat(500);
        String second = "乙".repeat(500);
        String third = "丙".repeat(500);
        String middleJson = """
                {
                  "metadata": {"file_suffix": "docx"},
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "text", "index": 0, "content": [{"type": "text", "content": "%s"}]},
                        {"type": "image", "index": 1, "content": [
                          {"type": "image_body", "image_path": "images/page_0_image_0.jpg", "content": ""}
                        ]},
                        {"type": "text", "index": 2, "content": [{"type": "text", "content": "%s"}]},
                        {"type": "text", "index": 3, "content": [{"type": "text", "content": "%s"}]}
                      ]
                    }
                  ]
                }
                """.formatted(first, second, third);

        DocumentExtractor.Extraction extraction = MineruDocumentExtractor.parseZip(
                zip("middle_json.json", middleJson), DocumentFormat.DOCX);

        List<ExtractedBlock> blocks = extraction.blocks();
        assertThat(blocks).extracting(ExtractedBlock::blockType).doesNotContain("IMAGE");
        assertThat(blocks).extracting(ExtractedBlock::text).containsExactly(first, second, third);
        assertThat(blocks).extracting(ExtractedBlock::pageNo).containsExactly(1, 1, 2);
        assertThat(blocks).extracting(ExtractedBlock::blockIndex).containsExactly(0, 1, 2);
        assertThat(blocks).allSatisfy(block -> assertThat(block.slideNo()).isNull());
        assertThat(extraction.pageCount()).isEqualTo(2);
    }

    @Test
    void keepsShortDocxTextOnFirstPage() throws IOException {
        String middleJson = """
                {
                  "metadata": {"file_suffix": "docx"},
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "paragraph_title", "index": 0, "content": [{"type": "text", "content": "第一章"}]},
                        {"type": "text", "index": 1, "content": [{"type": "text", "content": "正文内容"}]}
                      ]
                    }
                  ]
                }
                """;

        DocumentExtractor.Extraction extraction = MineruDocumentExtractor.parseZip(
                zip("middle_json.json", middleJson), DocumentFormat.DOCX);

        assertThat(extraction.pageCount()).isEqualTo(1);
        assertThat(extraction.blocks()).hasSize(2);
        assertThat(extraction.blocks()).allSatisfy(block -> assertThat(block.pageNo()).isEqualTo(1));
    }

    @Test
    void rejectsDocxWhoseOnlyBlockIsAnImage() throws IOException {
        String middleJson = """
                {
                  "metadata": {"file_suffix": "docx"},
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "image", "index": 0, "content": [
                          {"type": "image_body", "image_path": "images/page_0_image_0.jpg", "content": ""}
                        ]}
                      ]
                    }
                  ]
                }
                """;

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> MineruDocumentExtractor.parseZip(zip("middle_json.json", middleJson), DocumentFormat.DOCX));

        assertThat(exception).hasMessageContaining("未从文档中提取到文本");
    }

    @Test
    void separatesNestedTableRowsFromMineruHtml() throws IOException {
        String middleJson = """
                {
                  "pages": [
                    {
                      "page_idx": 0,
                      "blocks": [
                        {"type": "table", "index": 0, "content": [
                          {"type": "table_body", "content": "<table><tr><td><p>外层单元格文本</p><table><tr><td><p>内层甲</p></td><td><p>内层乙</p></td></tr></table></td></tr></table>"}
                        ]}
                      ]
                    }
                  ]
                }
                """;

        DocumentExtractor.Extraction extraction = MineruDocumentExtractor.parseZip(
                zip("middle_json.json", middleJson), DocumentFormat.PDF);

        assertThat(extraction.blocks()).hasSize(1);
        assertThat(extraction.blocks().get(0).blockType()).isEqualTo("TABLE");
        assertThat(extraction.blocks().get(0).text()).isEqualTo("外层单元格文本\n内层甲\t内层乙");
    }

    private static byte[] zip(String entryName, String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
}
