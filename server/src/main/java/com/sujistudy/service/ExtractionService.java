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
import com.sujistudy.extract.PdfDocumentExtractor;
import com.sujistudy.extract.PptxDocumentExtractor;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ExtractionService {

    private static final Logger LOGGER = LoggerFactory.getLogger(ExtractionService.class);
    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^#{1,6}\\s+(.+?)(?:\\s+#+)?$");
    private static final String BLOCK_IMAGE = "IMAGE";
    private static final String BLOCK_PARAGRAPH = "PARAGRAPH";
    private static final String IMAGE_NOT_RECOGNIZED = "图片中未识别到可读文字，请换一张更清晰的题干图片后重试";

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

    @Transactional
    public ExtractionResult extract(Long materialId) {
        validateMaterialId(materialId);
        // 同一材料的抽取按顺序执行，避免并发请求重复写入文本块。
        Material material = materialMapper.selectOne(Wrappers.<Material>lambdaQuery()
                .eq(Material::getId, materialId)
                .last("FOR UPDATE"));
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
        DocumentExtractor.Extraction extraction = textDocument ? extractText(document) : extract(document);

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

    private DocumentExtractor.Extraction extract(byte[] document) {
        DocumentFormat format = DocumentFormat.detect(document);
        if ("mineru".equalsIgnoreCase(docParser.strip())) {
            try {
                return mineruExtractor.extractWithPageCount(new ByteArrayInputStream(document));
            } catch (RuntimeException exception) {
                LOGGER.warn("DOC parser fallback to pdfbox", exception);
            }
        }
        DocumentExtractor extractor = switch (format) {
            case PDF -> pdfExtractor;
            case PPTX -> pptxExtractor;
            case DOCX -> docxExtractor;
        };
        return extractor.extractWithPageCount(new ByteArrayInputStream(document));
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

    public static class MaterialNotFoundException extends IllegalArgumentException {

        public MaterialNotFoundException(String message) {
            super(message);
        }
    }
}
