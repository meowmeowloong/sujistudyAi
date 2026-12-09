package com.sujistudy.extract;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public enum DocumentFormat {

    PDF(".pdf", "application/pdf"),
    PPTX(".pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    DOCX(".docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    private static final String WORD_ENTRY = "word/document.xml";
    private static final String SLIDE_ENTRY = "ppt/presentation.xml";
    private static final int MAX_ZIP_ENTRIES = 4096;
    private static final Charset GB18030 = Charset.forName("GB18030");
    private static final String ENCRYPTED_OR_LEGACY_MESSAGE =
            "该文档已加密或为旧版 Office 格式，请另存为未加密的 .docx 或 .pptx";
    private static final String UNKNOWN_ZIP_MESSAGE = "无法识别的 ZIP 包，请确认是 .docx 或 .pptx";
    private static final String UNSUPPORTED_MESSAGE = "仅支持 PDF、PPTX 与 DOCX 文档";

    private final String extension;
    private final String contentType;

    DocumentFormat(String extension, String contentType) {
        this.extension = extension;
        this.contentType = contentType;
    }

    public String extension() {
        return extension;
    }

    public String contentType() {
        return contentType;
    }

    public static boolean supports(byte[] bytes) {
        try {
            detect(bytes);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    public static boolean isBinary(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        if (isZip(bytes) || hasHeader(bytes, 0xD0, 0xCF, 0x11, 0xE0) || startsWith(bytes, '%', 'P', 'D', 'F')) {
            return true;
        }
        for (byte b : bytes) {
            if (b >= 0 && b < 0x20 && b != '\t' && b != '\n' && b != '\r' && b != '\f') {
                return true;
            }
        }
        return false;
    }

    public static DocumentFormat detect(byte[] bytes) {
        if (startsWith(bytes, '%', 'P', 'D', 'F')) {
            return PDF;
        }
        if (hasHeader(bytes, 0xD0, 0xCF, 0x11, 0xE0)) {
            throw new IllegalArgumentException(ENCRYPTED_OR_LEGACY_MESSAGE);
        }
        if (isZip(bytes)) {
            DocumentFormat zipped = zipFormat(bytes);
            if (zipped != null) {
                return zipped;
            }
            throw new IllegalArgumentException(UNKNOWN_ZIP_MESSAGE);
        }
        throw new IllegalArgumentException(UNSUPPORTED_MESSAGE);
    }

    private static DocumentFormat zipFormat(byte[] bytes) {
        try {
            return zipFormat(bytes, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException | IOException exception) {
            try {
                return zipFormat(bytes, GB18030);
            } catch (IllegalArgumentException | IOException fallbackException) {
                return null;
            }
        }
    }

    private static DocumentFormat zipFormat(byte[] bytes, Charset charset) throws IOException {
        boolean word = false;
        boolean slides = false;
        int entryCount = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), charset)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    return null;
                }
                String name = entry.getName().replace('\\', '/');
                if (WORD_ENTRY.equals(name)) {
                    word = true;
                } else if (SLIDE_ENTRY.equals(name)) {
                    slides = true;
                }
                if (word && slides) {
                    break;
                }
            }
        }
        if (word) {
            return DOCX;
        }
        return slides ? PPTX : null;
    }

    public static boolean isZip(byte[] bytes) {
        return bytes != null && bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K'
                && bytes[2] == (byte) 0x03 && bytes[3] == (byte) 0x04;
    }

    // 图片按对象头魔数判断，扩展名与上传时的材料类型都不作为依据。
    public static boolean isImage(byte[] bytes) {
        return imageContentType(bytes) != null;
    }

    public static String imageContentType(byte[] bytes) {
        if (bytes == null || bytes.length < 3) {
            return null;
        }
        if (hasHeader(bytes, 0xFF, 0xD8, 0xFF)) {
            return "image/jpeg";
        }
        if (hasHeader(bytes, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return "image/png";
        }
        if (hasHeader(bytes, 'G', 'I', 'F', '8')) {
            return "image/gif";
        }
        if (hasHeader(bytes, 'B', 'M')) {
            return "image/bmp";
        }
        if (bytes.length >= 12 && startsWith(bytes, 'R', 'I', 'F', 'F')
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static boolean startsWith(byte[] bytes, char... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (bytes[index] != (byte) prefix[index]) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasHeader(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int index = 0; index < prefix.length; index++) {
            if ((bytes[index] & 0xFF) != prefix[index]) {
                return false;
            }
        }
        return true;
    }
}
