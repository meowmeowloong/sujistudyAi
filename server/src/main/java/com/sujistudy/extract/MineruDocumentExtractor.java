package com.sujistudy.extract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Component
public class MineruDocumentExtractor implements DocumentExtractor {

    private static final Logger LOGGER = LoggerFactory.getLogger(MineruDocumentExtractor.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int WAIT_TIMEOUT_SECONDS = 600;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(WAIT_TIMEOUT_SECONDS + 30L);

    private final String baseUrl;
    private final HttpClient httpClient;

    public MineruDocumentExtractor(@Value("${SUJISTUDY_MINERU_URL:http://127.0.0.1:8101}") String baseUrl) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public Extraction extractWithPageCount(InputStream in) {
        byte[] source;
        try {
            source = in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalArgumentException("读取文档失败", exception);
        }
        DocumentFormat format = DocumentFormat.detect(source);

        Path temp = null;
        try {
            temp = Files.createTempFile("sujistudy-mineru-", format.extension());
            Files.write(temp, source);
            byte[] document = Files.readAllBytes(temp);
            byte[] zip = request(document, format);
            return parseZip(zip, format);
        } catch (IOException exception) {
            throw new IllegalStateException("MinerU 解析失败：" + exception.getMessage(), exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MinerU 解析被中断", exception);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException exception) {
                    LOGGER.warn("删除 MinerU 临时文件 {} 失败", temp, exception);
                }
            }
        }
    }

    private byte[] request(byte[] document, DocumentFormat format) throws IOException, InterruptedException {
        String boundary = "----sujistudy" + UUID.randomUUID().toString().replace("-", "");
        byte[] body = multipartBody(document, format, boundary);
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/file_parse"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            String detail = new String(response.body(), StandardCharsets.UTF_8);
            if (detail.length() > 500) {
                detail = detail.substring(0, 500);
            }
            throw new IllegalStateException("MinerU 解析失败：HTTP " + response.statusCode()
                    + (detail.isBlank() ? "" : " " + detail));
        }
        return response.body();
    }

    private byte[] multipartBody(byte[] document, DocumentFormat format, String boundary) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(document.length + 1024);
        writeAscii(out, "--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"file\"; filename=\"material"
                + format.extension() + "\"\r\n");
        writeAscii(out, "Content-Type: " + format.contentType() + "\r\n\r\n");
        out.write(document);
        writeAscii(out, "\r\n");
        addField(out, boundary, "tier", "standard");
        addField(out, boundary, "ocr_mode", "auto");
        addField(out, boundary, "output_formats", "default");
        addField(out, boundary, "wait_timeout", Integer.toString(WAIT_TIMEOUT_SECONDS));
        writeAscii(out, "--" + boundary + "--\r\n");
        return out.toByteArray();
    }

    private static void addField(ByteArrayOutputStream out, String boundary, String name, String value)
            throws IOException {
        writeAscii(out, "--" + boundary + "\r\n");
        writeAscii(out, "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
        writeAscii(out, value + "\r\n");
    }

    private static void writeAscii(ByteArrayOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.US_ASCII));
    }

    static Extraction parseZip(byte[] zipBytes, DocumentFormat format) {
        byte[] middleJson = readMiddleJson(zipBytes);
        JsonNode root;
        try {
            root = OBJECT_MAPPER.readTree(middleJson);
        } catch (IOException exception) {
            throw new IllegalArgumentException("MinerU middle_json.json 无法解析", exception);
        }

        JsonNode pages = root.path("pages");
        if (!pages.isArray() || pages.isEmpty()) {
            throw new IllegalArgumentException("MinerU middle_json.json 缺少 pages");
        }

        List<ExtractedBlock> blocks = new ArrayList<>();
        int pagePosition = 0;
        for (JsonNode page : pages) {
            int pageIndex = page.path("page_idx").asInt(pagePosition);
            int number = pageIndex + 1;
            for (JsonNode block : page.path("blocks")) {
                String type = block.path("type").asText("");
                String text = blockText(block, type);
                if (text.isBlank()) {
                    continue;
                }
                blocks.add(new ExtractedBlock(blockType(type),
                        format == DocumentFormat.PDF ? number : null,
                        format == DocumentFormat.PPTX ? number : null,
                        blocks.size(), TextNormalizer.normalize(text.strip())));
            }
            pagePosition++;
        }

        if (blocks.isEmpty()) {
            throw new IllegalArgumentException("MinerU 返回的 ZIP 未包含文本块");
        }
        if (format == DocumentFormat.DOCX) {
            return repaginateDocx(blocks);
        }
        return new Extraction(blocks, pages.size());
    }

    private static Extraction repaginateDocx(List<ExtractedBlock> blocks) {
        List<ExtractedBlock> textBlocks = blocks.stream()
                .filter(block -> !"IMAGE".equals(block.blockType()))
                .toList();
        if (textBlocks.isEmpty()) {
            throw new IllegalArgumentException("未从文档中提取到文本，请检查扫描件或加密文件");
        }
        List<String> texts = textBlocks.stream().map(ExtractedBlock::text).toList();
        List<DocxPagination.Page> pages = DocxPagination.paginate(texts);
        List<ExtractedBlock> repaginated = new ArrayList<>();
        int cursor = 0;
        for (DocxPagination.Page page : pages) {
            for (String text : page.paragraphs()) {
                repaginated.add(new ExtractedBlock(textBlocks.get(cursor).blockType(), page.pageNo(), null,
                        repaginated.size(), text));
                cursor++;
            }
        }
        return new Extraction(repaginated, pages.size());
    }

    private static byte[] readMiddleJson(byte[] zipBytes) {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.equals("middle_json.json") || name.endsWith("/middle_json.json")) {
                    return zip.readAllBytes();
                }
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("MinerU 返回的 ZIP 无法读取", exception);
        }
        throw new IllegalArgumentException("MinerU 返回的 ZIP 缺少 middle_json.json");
    }

    private static String blockText(JsonNode block, String type) {
        if ("image".equals(type)) {
            return imagePaths(block);
        }
        JsonNode content = block.path("content");
        if (content.isTextual()) {
            return content.asText();
        }
        boolean list = "list".equals(type);
        List<String> parts = new ArrayList<>();
        StringBuilder inline = new StringBuilder();
        appendParts(content, parts, inline, list);
        flushInline(parts, inline);
        String text = String.join("\n", parts);
        return list ? stripListBullets(text) : text;
    }

    private static void appendParts(JsonNode content, List<String> parts, StringBuilder inline, boolean linePerItem) {
        if (!content.isArray()) {
            return;
        }
        for (JsonNode item : content) {
            boolean tablePart = item.path("type").asText("").startsWith("table_");
            if (tablePart) {
                flushInline(parts, inline);
            }
            JsonNode nested = item.path("content");
            if (nested.isTextual()) {
                inline.append(tablePart ? htmlToText(nested.asText()) : nested.asText());
            } else if (nested.isArray()) {
                appendParts(nested, parts, inline, false);
            }
            if (tablePart || linePerItem) {
                flushInline(parts, inline);
            }
        }
    }

    private static void flushInline(List<String> parts, StringBuilder inline) {
        addPart(parts, inline.toString());
        inline.setLength(0);
    }

    private static String imagePaths(JsonNode block) {
        List<String> paths = new ArrayList<>();
        JsonNode content = block.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                addPart(paths, item.path("image_path").asText(""));
            }
        }
        addPart(paths, block.path("image_path").asText(""));
        return String.join("\n", paths);
    }

    private static void addPart(List<String> parts, String value) {
        if (value != null && !value.isBlank()) {
            parts.add(value.strip());
        }
    }

    private static String htmlToText(String html) {
        String text = html.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>(?!\\s*</(?:t[dh]|tr|table)>)", "\n")
                .replaceAll("(?i)</table>", "\n")
                .replaceAll("(?i)</t[dh]>", "\t")
                .replaceAll("(?i)</tr>", "\n")
                .replaceAll("(?s)<[^>]+>", "");
        return HtmlUtils.htmlUnescape(text).lines()
                .map(line -> stripEdgeTabs(line.strip()))
                .filter(line -> !line.isEmpty())
                .collect(Collectors.joining("\n"));
    }

    private static String stripEdgeTabs(String line) {
        int start = 0;
        int end = line.length();
        while (start < end && line.charAt(start) == '\t') {
            start++;
        }
        while (end > start && line.charAt(end - 1) == '\t') {
            end--;
        }
        return line.substring(start, end);
    }

    private static String stripListBullets(String text) {
        return text.lines()
                .map(line -> line.replaceFirst("^\\s*[-*]\\s+", ""))
                .collect(Collectors.joining("\n"));
    }

    private static String blockType(String type) {
        return switch (type) {
            case "paragraph_title", "title" -> "TITLE";
            case "table" -> "TABLE";
            case "image" -> "IMAGE";
            default -> "PARAGRAPH";
        };
    }
}
