package com.sujistudy.extract;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentFormatTest {

    @Test
    void detectsPdfByHeader() {
        assertThat(DocumentFormat.detect("%PDF-1.7".getBytes(StandardCharsets.US_ASCII)))
                .isEqualTo(DocumentFormat.PDF);
        assertThat(DocumentFormat.supports("%PDF-1.7".getBytes(StandardCharsets.US_ASCII))).isTrue();
    }

    @Test
    void detectsPptxByPackageEntry() throws IOException {
        byte[] bytes = zip("ppt/presentation.xml", "<p:presentation/>");

        assertThat(DocumentFormat.detect(bytes)).isEqualTo(DocumentFormat.PPTX);
        assertThat(DocumentFormat.supports(bytes)).isTrue();
    }

    @Test
    void detectsDocxByPackageEntry() throws IOException {
        byte[] bytes = zip("word/document.xml", "<w:document/>");

        assertThat(DocumentFormat.detect(bytes)).isEqualTo(DocumentFormat.DOCX);
        assertThat(DocumentFormat.supports(bytes)).isTrue();
    }

    @Test
    void rejectsUnknownZipPackage() throws IOException {
        byte[] bytes = zip("xl/workbook.xml", "<workbook/>");

        assertThatThrownBy(() -> DocumentFormat.detect(bytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("无法识别的 ZIP 包，请确认是 .docx 或 .pptx");
        assertThat(DocumentFormat.supports(bytes)).isFalse();
    }

    @Test
    void rejectsEncryptedOrLegacyDocByOleHeader() {
        byte[] bytes = oleHeader();

        assertThatThrownBy(() -> DocumentFormat.detect(bytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("该文档已加密或为旧版 Office 格式，请另存为未加密的 .docx 或 .pptx");
        assertThat(DocumentFormat.supports(bytes)).isFalse();
    }

    @Test
    void rejectsCorruptedZipPackage() {
        byte[] bytes = corruptedZip();

        assertThatThrownBy(() -> DocumentFormat.detect(bytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("无法识别的 ZIP 包，请确认是 .docx 或 .pptx");
        assertThat(DocumentFormat.supports(bytes)).isFalse();
    }

    @Test
    void detectsDocxWithBackslashEntryName() throws IOException {
        byte[] bytes = zip("word\\document.xml", "<w:document/>");

        assertThat(DocumentFormat.detect(bytes)).isEqualTo(DocumentFormat.DOCX);
    }

    @Test
    void prefersDocxWhenPackageHasWordAndSlides() throws IOException {
        byte[] bytes = zipEntries("word/document.xml", "ppt/presentation.xml");

        assertThat(DocumentFormat.detect(bytes)).isEqualTo(DocumentFormat.DOCX);
    }

    @Test
    void detectsOfficePackagesAfterGbkEntryNames() throws IOException {
        Charset gbk = Charset.forName("GBK");
        byte[] docx = zipEntries(gbk, "课程/备注.txt", "word/document.xml");
        byte[] pptx = zipEntries(gbk, "课程/备注.txt", "ppt/presentation.xml");

        assertThat(DocumentFormat.detect(docx)).isEqualTo(DocumentFormat.DOCX);
        assertThat(DocumentFormat.detect(pptx)).isEqualTo(DocumentFormat.PPTX);
    }

    @Test
    void recognizesGbkArchiveAsNonOfficeZip() throws IOException {
        byte[] bytes = zipEntries(Charset.forName("GBK"), "课程/讲义.md");

        assertThat(DocumentFormat.isZip(bytes)).isTrue();
        assertThat(DocumentFormat.supports(bytes)).isFalse();
        assertThatThrownBy(() -> DocumentFormat.detect(bytes))
                .hasMessage("无法识别的 ZIP 包，请确认是 .docx 或 .pptx");
    }

    @Test
    void stopsScanningZipAfterEntryLimit() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (int index = 0; index <= 4096; index++) {
                zip.putNextEntry(new ZipEntry("extra/file-" + index + ".txt"));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write("<w:document/>".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        assertThat(DocumentFormat.supports(bytes.toByteArray())).isFalse();
        assertThatThrownBy(() -> DocumentFormat.detect(bytes.toByteArray()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("无法识别的 ZIP 包，请确认是 .docx 或 .pptx");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "image/jpeg | FF D8 FF E0 00 10 4A 46 49 46 00",
            "image/png  | 89 50 4E 47 0D 0A 1A 0A 00 00 00 0D",
            "image/gif  | 47 49 46 38 39 61 01 00 01 00 80 00",
            "image/bmp  | 42 4D 3E 00 00 00 00 00 00 00 36 00",
            "image/webp | 52 49 46 46 24 00 00 00 57 45 42 50",
    })
    void detectsImageByMagicBytes(String contentType, String hex) {
        byte[] bytes = hexBytes(hex);

        assertThat(DocumentFormat.isImage(bytes)).isTrue();
        assertThat(DocumentFormat.imageContentType(bytes)).isEqualTo(contentType);
        assertThat(DocumentFormat.supports(bytes)).isFalse();
    }

    @Test
    void treatsPlainTextAsNonImageEvenWhenItStartsWithBmpMarker() {
        byte[] bytes = "BMW 是一辆车的品牌，不是图片。".getBytes(StandardCharsets.UTF_8);

        assertThat(DocumentFormat.imageContentType(bytes)).isEqualTo("image/bmp");
        // 文本文件不是二进制，抽取流程不会把它当图片送进视觉模型。
        assertThat(DocumentFormat.isBinary(bytes)).isFalse();
    }

    @Test
    void ignoresUnknownBinaryAsImage() {
        assertThat(DocumentFormat.isImage(new byte[]{'a', 0, 'b'})).isFalse();
        assertThat(DocumentFormat.isImage(null)).isFalse();
    }

    private static byte[] hexBytes(String hex) {
        String[] parts = hex.strip().split("\\s+");
        byte[] bytes = new byte[parts.length];
        for (int index = 0; index < parts.length; index++) {
            bytes[index] = (byte) Integer.parseInt(parts[index], 16);
        }
        return bytes;
    }

    private static byte[] oleHeader() {
        byte[] bytes = new byte[512];
        bytes[0] = (byte) 0xD0;
        bytes[1] = (byte) 0xCF;
        bytes[2] = 0x11;
        bytes[3] = (byte) 0xE0;
        return bytes;
    }

    private static byte[] corruptedZip() {
        byte[] bytes = new byte[64];
        bytes[0] = 'P';
        bytes[1] = 'K';
        bytes[2] = 0x03;
        bytes[3] = 0x04;
        for (int index = 4; index < bytes.length; index++) {
            bytes[index] = (byte) 0xEE;
        }
        return bytes;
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

    private static byte[] zipEntries(String... entryNames) throws IOException {
        return zipEntries(StandardCharsets.UTF_8, entryNames);
    }

    private static byte[] zipEntries(Charset charset, String... entryNames) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, charset)) {
            for (String entryName : entryNames) {
                zip.putNextEntry(new ZipEntry(entryName));
                zip.write("<entry/>".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
