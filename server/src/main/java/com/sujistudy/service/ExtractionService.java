package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.extract.DocxDocumentExtractor;
import com.sujistudy.extract.DocumentExtractor;
import com.sujistudy.extract.DocumentFormat;
import com.sujistudy.extract.ExtractedBlock;
import com.sujistudy.extract.MineruDocumentExtractor;
import com.sujistudy.extract.PageRangeParser;
import com.sujistudy.extract.PdfDocumentExtractor;
import com.sujistudy.extract.PptxDocumentExtractor;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ExtractionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExtractionService.class);
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^#{1,6}\\s+(.+?)(?:\\s+#+)?$");
    private static final String BLOCK_IMAGE = "IMAGE";
    private static final String BLOCK_PARAGRAPH = "PARAGRAPH";
    private static final String IMAGE_NOT_RECOGNIZED = "图片中未识别到可读文字，请换一张更清晰的题干图片后重试";
    private static final int SCAN_PAGE_MIN_TEXT_LENGTH = 20;
    private static final int PAGE_RENDER_DPI = 150;
    private static final String PAGE_OCR_EXAM_PROMPT = "你是试卷与作业扫描页转写助手。请仔细按左右分栏与题目自然阅读顺序完整转写题干、选项、图表文字和题号，保持题号与选项一一对应；忽略页眉、页脚与水印。只输出转写文字，不要解释，不要总结，不要 Markdown 代码块。";
    private static final String PAGE_OCR_LECTURE_PROMPT = "你是讲义与课件扫描页转写助手。请按章节与版面阅读顺序完整转写正文、标题、列表、表格与公式关键文字；忽略页眉、页脚与水印。只输出转写文字，不要解释，不要总结，不要 Markdown 代码块。";

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final PdfDocumentExtractor pdfExtractor;
    private final PptxDocumentExtractor pptxExtractor;
    private final DocxDocumentExtractor docxExtractor;
    private final MineruDocumentExtractor mineruExtractor;
    private final ImageTextRecognizer imageTextRecognizer;
    private final String docParser;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();

    public ExtractionService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                             StorageProvider storageProvider, PdfDocumentExtractor pdfExtractor,
                             PptxDocumentExtractor pptxExtractor, DocxDocumentExtractor docxExtractor,
                             MineruDocumentExtractor mineruExtractor,
                             @Value("${SUJISTUDY_DOC_PARSER:mineru}") String docParser) {
        this(materialMapper, materialBlockMapper, storageProvider, pdfExtractor, pptxExtractor, docxExtractor,
                mineruExtractor, null, docParser);
    }

    @Autowired
    public ExtractionService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                             StorageProvider storageProvider, PdfDocumentExtractor pdfExtractor,
                             PptxDocumentExtractor pptxExtractor, DocxDocumentExtractor docxExtractor,
                             MineruDocumentExtractor mineruExtractor, @Nullable ImageTextRecognizer imageTextRecognizer,
                             @Value("${SUJISTUDY_DOC_PARSER:mineru}") String docParser) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.pdfExtractor = pdfExtractor;
        this.pptxExtractor = pptxExtractor;
        this.docxExtractor = docxExtractor;
        this.mineruExtractor = mineruExtractor;
        this.imageTextRecognizer = imageTextRecognizer;
        this.docParser = docParser;
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    @Transactional
    public ExtractionResult extract(Long materialId) {
        validateMaterialId(materialId);
        // 同一材料的抽取按顺序执行，避免并发请求重复写入文本块。
        var materialQuery = Wrappers.<Material>lambdaQuery().eq(Material::getId, materialId);
        if (localRowLockManager.supportsSelectForUpdate()) {
            materialQuery.last("FOR UPDATE");
        } else {
            localRowLockManager.lockRow("material", materialId);
        }
        Material material = materialMapper.selectOne(materialQuery);
        if (material == null) {
            material = materialMapper.selectById(materialId);
        }
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在，请先创建材料并完成上传");
        }
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        if (material.getMaterialType() == MaterialType.VIDEO) {
            throw new IllegalArgumentException("不支持该类型的文档抽取：" + material.getMaterialType());
        }
        byte[] document;
        try (InputStream in = storageProvider.getObject(objectKey)) {
            document = in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException("读取文档失败", exception);
        }
        // 单张图片没有 PDF 页面结构，按对象头识别后走视觉模型转写题干。
        // 先判二进制，避免「BMW…」这类文本开头被误当成 BMP 图片。
        if (DocumentFormat.isBinary(document) && DocumentFormat.isImage(document)) {
            return extractImage(materialId, objectKey, document);
        }
        boolean textDocument = !DocumentFormat.supports(document) && !DocumentFormat.isBinary(document);
        DocumentExtractor.Extraction extraction = textDocument ? extractText(document) : extract(material, document);

        List<MaterialBlock> blocks = extraction.blocks().stream()
                .map(block -> toMaterialBlock(materialId, block))
                .toList();
        var deleteQuery = Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId);
        if (textDocument) {
            deleteQuery.ne(MaterialBlock::getBlockType, "IMAGE");
        }
        materialBlockMapper.delete(deleteQuery);
        if (!blocks.isEmpty()) {
            materialBlockMapper.insert(blocks);
        }
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getPageCount, extraction.pageCount()));
        return new ExtractionResult(materialId, blocks.size(), extraction.pageCount());
    }

    // 图片材料固定一页：识别出的题干存文本块，原图存图片块，预览页据此显示第 1 页。
    private ExtractionResult extractImage(Long materialId, String objectKey, byte[] document) {
        if (imageTextRecognizer == null) {
            throw new IllegalStateException("图片题干识别能力未启用，请检查视觉模型配置");
        }
        String contentType = DocumentFormat.imageContentType(document);
        String text;
        try {
            Optional<String> recognized = imageTextRecognizer.recognize(document, contentType);
            if (recognized.isEmpty() || recognized.get().isBlank()) {
                throw new IllegalArgumentException(IMAGE_NOT_RECOGNIZED);
            }
            text = recognized.get();
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 图片题干识别失败", materialId, exception);
            throw new IllegalStateException("图片题干识别失败，请稍后重试", exception);
        }

        List<MaterialBlock> blocks = new ArrayList<>();
        blocks.add(materialBlock(materialId, BLOCK_PARAGRAPH, 0, text));
        blocks.add(materialBlock(materialId, BLOCK_IMAGE, 1, imageMetadata(objectKey, document, contentType)));

        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId));
        materialBlockMapper.insert(blocks);
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getPageCount, 1));
        return new ExtractionResult(materialId, blocks.size(), 1);
    }

    private static MaterialBlock materialBlock(Long materialId, String blockType, int blockIndex, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(materialId);
        block.setBlockType(blockType);
        block.setPageNo(1);
        block.setBlockIndex(blockIndex);
        block.setText(text);
        return block;
    }

    private String imageMetadata(String objectKey, byte[] document, String contentType) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("pageNo", 1);
        metadata.put("objectKey", objectKey);
        metadata.put("contentType", contentType);
        metadata.put("sizeBytes", document.length);
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("图片页面元数据序列化失败", exception);
        }
    }

    public List<MaterialBlock> listBlocks(Long materialId) {
        validateMaterialId(materialId);
        if (materialMapper.selectById(materialId) == null) {
            throw new MaterialNotFoundException("材料不存在");
        }
        return materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .orderByAsc(MaterialBlock::getBlockIndex));
    }

    @Transactional
    public PageOcrResult ocrPages(Long materialId, String pagesSpec) {
        validateMaterialId(materialId);
        var materialQuery = Wrappers.<Material>lambdaQuery().eq(Material::getId, materialId);
        if (localRowLockManager.supportsSelectForUpdate()) {
            materialQuery.last("FOR UPDATE");
        } else {
            localRowLockManager.lockRow("material", materialId);
        }
        Material material = materialMapper.selectOne(materialQuery);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在，请先创建材料并完成上传");
        }
        if (material.getMaterialType() == MaterialType.VIDEO) {
            throw new IllegalArgumentException("不支持对视频材料识别页码");
        }
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }
        if (imageTextRecognizer == null) {
            throw new IllegalStateException("视觉识别能力未启用，请检查视觉模型配置");
        }
        byte[] document;
        try (InputStream in = storageProvider.getObject(objectKey)) {
            document = in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException("读取文档失败", exception);
        }
        if (!(document.length >= 4 && document[0] == '%' && document[1] == 'P'
                && document[2] == 'D' && document[3] == 'F')) {
            throw new IllegalArgumentException("该材料不是 PDF");
        }
        String normalizedSpec = PageRangeParser.normalizeAndValidateSyntax(pagesSpec);
        int pageCount;
        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(document);
             PDDocument pdf = Loader.loadPDF(source)) {
            pageCount = pdf.getNumberOfPages();
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法渲染 PDF，请检查文件是否有效", exception);
        }
        List<Integer> pages = PageRangeParser.parse(normalizedSpec, pageCount, true);
        Map<Integer, PageOcrPage> recognized = recognizePdfPages(document, pages,
                material.getMaterialType(), materialId);
        List<Integer> processedPages = new ArrayList<>(recognized.keySet());
        int updatedBlocks = 0;
        if (!processedPages.isEmpty()) {
            List<MaterialBlock> existingBlocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, materialId)
                    .orderByAsc(MaterialBlock::getBlockIndex));
            if (existingBlocks == null) {
                existingBlocks = List.of();
            }
            materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, materialId)
                    .in(MaterialBlock::getPageNo, processedPages)
                    .in(MaterialBlock::getBlockType, List.of(BLOCK_PARAGRAPH, BLOCK_IMAGE)));

            List<MaterialBlock> combined = new ArrayList<>();
            for (MaterialBlock existing : existingBlocks) {
                if (existing == null) {
                    continue;
                }
                if (existing.getPageNo() != null && recognized.containsKey(existing.getPageNo())
                        && (BLOCK_PARAGRAPH.equals(existing.getBlockType())
                        || BLOCK_IMAGE.equals(existing.getBlockType()))) {
                    continue;
                }
                combined.add(existing);
            }
            Set<MaterialBlock> newBlocks = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Integer pageNo : processedPages) {
                PageOcrPage page = recognized.get(pageNo);
                MaterialBlock paragraph = pageBlock(materialId, BLOCK_PARAGRAPH, pageNo, page.text());
                combined.add(paragraph);
                newBlocks.add(paragraph);
                updatedBlocks++;
                if (page.imageMetadata() != null) {
                    MaterialBlock image = pageBlock(materialId, BLOCK_IMAGE, pageNo, page.imageMetadata());
                    combined.add(image);
                    newBlocks.add(image);
                    updatedBlocks++;
                }
            }
            combined.sort(Comparator
                    .comparingInt((MaterialBlock block) ->
                            block.getPageNo() == null ? Integer.MAX_VALUE : block.getPageNo())
                    .thenComparingInt(block ->
                            block.getBlockIndex() == null ? Integer.MAX_VALUE : block.getBlockIndex()));
            List<MaterialBlock> toInsert = new ArrayList<>();
            for (int index = 0; index < combined.size(); index++) {
                MaterialBlock block = combined.get(index);
                if (newBlocks.contains(block)) {
                    block.setBlockIndex(index);
                    toInsert.add(block);
                } else if (block.getId() != null
                        && (block.getBlockIndex() == null || block.getBlockIndex() != index)) {
                    block.setBlockIndex(index);
                    materialBlockMapper.updateById(block);
                }
            }
            if (!toInsert.isEmpty()) {
                materialBlockMapper.insert(toInsert);
            }

            var update = Wrappers.<Material>lambdaUpdate()
                    .eq(Material::getId, materialId)
                    .set(Material::getPageCount, pageCount)
                    .set(Material::getOcrPagesSpec, normalizedSpec);
            if ("FAILED".equals(material.getStatus())) {
                update.set(Material::getStatus, "READY")
                        .set(Material::getPreprocessError, null);
                material.setStatus("READY");
                material.setPreprocessError(null);
            }
            materialMapper.update(null, update);
            material.setPageCount(pageCount);
            material.setOcrPagesSpec(normalizedSpec);
        }
        return new PageOcrResult(material, List.copyOf(processedPages), updatedBlocks);
    }

    public PageOcrResult recognizePages(Long materialId, String pagesSpec) {
        return ocrPages(materialId, pagesSpec);
    }

    private DocumentExtractor.Extraction extractText(byte[] document) {
        String raw = new String(document, StandardCharsets.UTF_8);
        if (raw.startsWith("\uFEFF")) {
            raw = raw.substring(1);
        }
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        List<ExtractedBlock> blocks = new ArrayList<>();
        StringBuilder paragraph = new StringBuilder();
        boolean inCodeFence = false;
        for (String line : normalized.split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.startsWith("```") || stripped.startsWith("~~~")) {
                inCodeFence = !inCodeFence;
            } else if (!inCodeFence) {
                Matcher heading = MARKDOWN_HEADING.matcher(stripped);
                if (heading.matches()) {
                    flushParagraph(paragraph, blocks);
                    String title = heading.group(1).strip();
                    if (!title.isEmpty()) {
                        blocks.add(new ExtractedBlock("TITLE", 1, null, blocks.size(), title));
                    }
                    continue;
                }
            }
            if (line.isBlank()) {
                flushParagraph(paragraph, blocks);
            } else {
                if (paragraph.length() > 0) {
                    paragraph.append('\n');
                }
                paragraph.append(line.stripTrailing());
            }
        }
        flushParagraph(paragraph, blocks);
        return new DocumentExtractor.Extraction(blocks, 1);
    }

    private static void flushParagraph(StringBuilder paragraph, List<ExtractedBlock> blocks) {
        if (paragraph.length() == 0) {
            return;
        }
        String text = paragraph.toString().strip();
        paragraph.setLength(0);
        if (!text.isEmpty()) {
            blocks.add(new ExtractedBlock("PARAGRAPH", 1, null, blocks.size(), text));
        }
    }

    private DocumentExtractor.Extraction extract(Material material, byte[] document) {
        DocumentFormat format = DocumentFormat.detect(document);
        if ("mineru".equalsIgnoreCase(docParser.strip())) {
            try {
                return mineruExtractor.extractWithPageCount(new ByteArrayInputStream(document));
            } catch (RuntimeException exception) {
                LOGGER.warn("DOC parser fallback to pdfbox", exception);
            }
        }
        if (format == DocumentFormat.PDF) {
            return extractPdfBox(document, material);
        }
        DocumentExtractor extractor = switch (format) {
            case PDF -> pdfExtractor;
            case PPTX -> pptxExtractor;
            case DOCX -> docxExtractor;
        };
        return extractor.extractWithPageCount(new ByteArrayInputStream(document));
    }

    private DocumentExtractor.Extraction extractPdfBox(byte[] document, Material material) {
        DocumentExtractor.Extraction extraction = pdfExtractor.extractWithPageCount(new ByteArrayInputStream(document));
        Map<Integer, String> pageTexts;
        try {
            pageTexts = pdfExtractor.extractPageTexts(new ByteArrayInputStream(document));
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 按页抽取 PDF 文本失败", material.getId(), exception);
            return extraction;
        }
        if (pageTexts == null || pageTexts.isEmpty()) {
            return extraction;
        }
        int pageCount = extraction.pageCount() > 0 ? extraction.pageCount() : pageTexts.size();
        List<Integer> suspectedPages = new ArrayList<>();
        for (int pageNo = 1; pageNo <= pageCount; pageNo++) {
            if (effectiveTextLength(pageTexts.get(pageNo)) < SCAN_PAGE_MIN_TEXT_LENGTH) {
                suspectedPages.add(pageNo);
            }
        }
        if (suspectedPages.isEmpty()) {
            return extraction;
        }
        if (imageTextRecognizer == null) {
            if (suspectedPages.size() == pageCount) {
                throw new IllegalArgumentException("文档为扫描版 PDF 且未启用视觉识别，请检查扫描件或视觉模型配置");
            }
            LOGGER.warn("材料 {} 存在 {} 个疑似扫描页但未启用视觉识别，跳过这些页",
                    material.getId(), suspectedPages.size());
            return extraction;
        }
        List<Integer> requestedPages = PageRangeParser.parse(material.getOcrPagesSpec(), pageCount, false);
        Set<Integer> suspectedSet = new HashSet<>(suspectedPages);
        List<Integer> selectedPages = requestedPages.stream()
                .filter(suspectedSet::contains)
                .sorted()
                .toList();
        if (selectedPages.isEmpty()) {
            return extraction;
        }
        Map<Integer, PageOcrPage> recognized = recognizePdfPages(document, selectedPages,
                material.getMaterialType(), material.getId());
        if (recognized.isEmpty()) {
            if (extraction.blocks().isEmpty()) {
                throw new IllegalArgumentException("未从扫描版 PDF 中识别到文本，请检查文件清晰度或识别页码设置");
            }
            return extraction;
        }
        List<ExtractedBlock> combined = new ArrayList<>();
        for (ExtractedBlock block : extraction.blocks()) {
            if (block.pageNo() != null && recognized.containsKey(block.pageNo())
                    && !BLOCK_IMAGE.equals(block.blockType())) {
                continue;
            }
            combined.add(block);
        }
        for (Map.Entry<Integer, PageOcrPage> entry : recognized.entrySet()) {
            int pageNo = entry.getKey();
            PageOcrPage page = entry.getValue();
            combined.add(new ExtractedBlock(BLOCK_PARAGRAPH, pageNo, null, 0, page.text()));
            if (page.imageMetadata() != null) {
                combined.add(new ExtractedBlock(BLOCK_IMAGE, pageNo, null, 0, page.imageMetadata()));
            }
        }
        combined.sort(Comparator.comparingInt(block ->
                block.pageNo() == null ? Integer.MAX_VALUE : block.pageNo()));
        List<ExtractedBlock> reindexed = new ArrayList<>(combined.size());
        for (int index = 0; index < combined.size(); index++) {
            ExtractedBlock block = combined.get(index);
            reindexed.add(new ExtractedBlock(block.blockType(), block.pageNo(), block.slideNo(), index, block.text()));
        }
        return new DocumentExtractor.Extraction(reindexed, pageCount);
    }

    private Map<Integer, PageOcrPage> recognizePdfPages(byte[] document, List<Integer> pages,
                                                        MaterialType type, Long materialId) {
        Map<Integer, PageOcrPage> recognizedPages = new TreeMap<>();
        String prompt = pageOcrPrompt(type);
        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(document);
             PDDocument pdf = Loader.loadPDF(source)) {
            PDFRenderer renderer = new PDFRenderer(pdf);
            for (int pageNo : pages) {
                if (pageNo < 1 || pageNo > pdf.getNumberOfPages()) {
                    continue;
                }
                try {
                    BufferedImage image = renderer.renderImageWithDPI(pageNo - 1, PAGE_RENDER_DPI, ImageType.RGB);
                    byte[] png = toPng(image);
                    Optional<String> recognized = imageTextRecognizer.recognize(png, "image/png", prompt);
                    if (recognized == null || recognized.isEmpty() || recognized.get().isBlank()) {
                        LOGGER.warn("材料 {} 第 {} 页视觉识别未返回文字", materialId, pageNo);
                        continue;
                    }
                    String metadata = storePageImage(materialId, pageNo, png, image.getWidth(), image.getHeight());
                    recognizedPages.put(pageNo, new PageOcrPage(recognized.get().strip(), metadata));
                } catch (RuntimeException exception) {
                    LOGGER.warn("材料 {} 第 {} 页视觉识别失败，跳过该页", materialId, pageNo, exception);
                }
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法渲染 PDF 页面", exception);
        }
        return recognizedPages;
    }

    static String pageOcrPrompt(MaterialType type) {
        if (type == MaterialType.PAST_EXAM || type == MaterialType.QUIZ || type == MaterialType.ASSIGNMENT) {
            return PAGE_OCR_EXAM_PROMPT;
        }
        return PAGE_OCR_LECTURE_PROMPT;
    }

    private static int effectiveTextLength(String text) {
        if (text == null) {
            return 0;
        }
        return (int) text.codePoints()
                .filter(codePoint -> !Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint))
                .count();
    }

    private static byte[] toPng(BufferedImage image) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException exception) {
            throw new IllegalStateException("页面图片编码失败", exception);
        }
    }

    private String storePageImage(Long materialId, int pageNo, byte[] png, int width, int height) {
        String key = "materials/" + materialId + "/pages/page-" + pageNo + ".png";
        try {
            storageProvider.putObject(key, new ByteArrayInputStream(png), png.length, "image/png");
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 第 {} 页渲染图片保存失败", materialId, pageNo, exception);
            return null;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("pageNo", pageNo);
        metadata.put("objectKey", key);
        metadata.put("width", width);
        metadata.put("height", height);
        metadata.put("sizeBytes", png.length);
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("页面元数据序列化失败", exception);
        }
    }

    private static MaterialBlock pageBlock(Long materialId, String blockType, int pageNo, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setMaterialId(materialId);
        block.setBlockType(blockType);
        block.setPageNo(pageNo);
        block.setText(text);
        return block;
    }

    private void validateMaterialId(Long materialId) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
    }

    private MaterialBlock toMaterialBlock(Long materialId, ExtractedBlock block) {
        MaterialBlock materialBlock = new MaterialBlock();
        materialBlock.setMaterialId(materialId);
        materialBlock.setBlockType(block.blockType());
        materialBlock.setPageNo(block.pageNo());
        materialBlock.setSlideNo(block.slideNo());
        materialBlock.setBlockIndex(block.blockIndex());
        materialBlock.setText(block.text());
        return materialBlock;
    }

    public record ExtractionResult(Long materialId, int blockCount, int pageCount) {
    }

    public record PageOcrResult(Material material, List<Integer> processedPages, int updatedBlocks) {
    }

    private record PageOcrPage(String text, String imageMetadata) {
    }

    public static class MaterialNotFoundException extends IllegalArgumentException {

        public MaterialNotFoundException(String message) {
            super(message);
        }
    }
}
