package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Question;
import com.sujistudy.extract.DocumentFormat;
import com.sujistudy.extract.ExtractedQuestion;
import com.sujistudy.extract.HeuristicQuestionExtractor;
import com.sujistudy.extract.MaterialOcrText;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

@Service
public class QuestionExtractionService {

    private static final String BLOCK_TITLE = "TITLE";
    private static final String BLOCK_PARAGRAPH = "PARAGRAPH";
    private static final String BLOCK_TABLE = "TABLE";
    private static final String BLOCK_IMAGE = "IMAGE";
    private static final int MIN_EXAMPLE_STEM_LENGTH = 6;
    private static final int MIN_EXAMPLE_COUNT = 2;

    private final MaterialMapper materialMapper;
    private final QuestionMapper questionMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final HeuristicQuestionExtractor heuristicQuestionExtractor;
    private final ExtractionService extractionService;
    private final PptxImageTextService pptxImageTextService;
    private final TransactionTemplate transaction;
    private LocalRowLockManager localRowLockManager = LocalRowLockManager.withoutLocking();

    public QuestionExtractionService(MaterialMapper materialMapper, QuestionMapper questionMapper,
                                     MaterialBlockMapper materialBlockMapper, StorageProvider storageProvider,
                                     HeuristicQuestionExtractor heuristicQuestionExtractor,
                                     ExtractionService extractionService,
                                     PptxImageTextService pptxImageTextService,
                                     PlatformTransactionManager transactionManager) {
        this.materialMapper = materialMapper;
        this.questionMapper = questionMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.heuristicQuestionExtractor = heuristicQuestionExtractor;
        this.extractionService = extractionService;
        this.pptxImageTextService = pptxImageTextService;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Autowired(required = false)
    public void setLocalRowLockManager(LocalRowLockManager localRowLockManager) {
        if (localRowLockManager != null) {
            this.localRowLockManager = localRowLockManager;
        }
    }

    public QuestionExtractionResult extract(Long materialId) {
        validateMaterialId(materialId);
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在，请先创建材料并完成上传");
        }
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        byte[] document = null;
        List<MaterialBlock> blocks = listBlocks(materialId);
        String text = joinText(blocks);
        if (text.isBlank()) {
            document = readObject(objectKey);
            if (DocumentFormat.supports(document) || DocumentFormat.isImage(document)) {
                // 图片材料由抽取服务调用视觉模型转写题干，这里只重新读取文本块。
                extractionService.extract(materialId);
                blocks = listBlocks(materialId);
                text = joinText(blocks);
            } else if (DocumentFormat.isBinary(document)) {
                DocumentFormat.detect(document);
            } else {
                text = new String(document, StandardCharsets.UTF_8);
            }
        }

        if (material.getMaterialType() == MaterialType.PAST_EXAM) {
            if (document == null) {
                document = readObject(objectKey);
            }
            if (DocumentFormat.supports(document)
                    && DocumentFormat.detect(document) == DocumentFormat.PPTX) {
                pptxImageTextService.recognize(materialId, document, material.getMaterialType());
                blocks = listBlocks(materialId);
                text = joinText(blocks);
            }
        }

        if (text.isBlank()) {
            throw new IllegalArgumentException("未从文档中提取到文本，请检查扫描件或加密文件");
        }
        return replaceQuestions(materialId, material, text, blocks);
    }

    QuestionExtractionResult extractExamplesFromBlocks(Material material) {
        Long materialId = material.getId();
        List<MaterialBlock> blocks = listBlocks(materialId);
        return replaceQuestions(materialId, material, joinText(blocks), blocks);
    }

    private QuestionExtractionResult replaceQuestions(Long materialId, Material material, String text,
                                                      List<MaterialBlock> blocks) {
        MaterialType type = material.getMaterialType();
        boolean exampleSource = type == MaterialType.LECTURE_PDF || type == MaterialType.SLIDE;
        List<ExtractedQuestion> questions = exampleSource ? findExamples(text) : heuristicQuestionExtractor.extract(text);
        ObjectMapper objectMapper = new ObjectMapper();
        return transaction.execute(status -> {
            if (exampleSource) {
                // 与覆盖上传共用材料行锁，确保抽取结果仍对应当前文件。
                var materialQuery = Wrappers.<Material>lambdaQuery().eq(Material::getId, materialId);
                if (localRowLockManager.supportsSelectForUpdate()) {
                    materialQuery.last("FOR UPDATE");
                } else {
                    localRowLockManager.lockRow("material", materialId);
                }
                Material current = materialMapper.selectOne(materialQuery);
                if (current == null || !Objects.equals(current.getObjectKey(), material.getObjectKey())) {
                    return new QuestionExtractionResult(materialId, 0);
                }
            }
            questionMapper.delete(Wrappers.<Question>lambdaQuery().eq(Question::getMaterialId, materialId));
            for (ExtractedQuestion extracted : questions) {
                MaterialBlock anchor = anchorBlock(blocks, extracted);
                Question question = new Question();
                question.setMaterialId(materialId);
                question.setSourceType(type == MaterialType.VIDEO ? null : type);
                question.setQuestionNo(extracted.questionNo());
                question.setQuestionType(extracted.questionType());
                question.setSection(extracted.section());
                question.setStem(extracted.stem());
                question.setAnswer(extracted.answer());
                question.setPageNo(extracted.pageNo() != null ? extracted.pageNo()
                        : anchor == null ? null : anchor.getPageNo());
                question.setSlideNo(extracted.slideNo() != null ? extracted.slideNo()
                        : anchor == null ? null : anchor.getSlideNo());
                question.setBlockIndex(extracted.blockIndex());
                try {
                    question.setOptionsJson(extracted.options().isEmpty()
                            ? null : objectMapper.writeValueAsString(extracted.options()));
                    question.setImageRefsJson(extracted.imageRefs().isEmpty()
                            ? null : objectMapper.writeValueAsString(extracted.imageRefs()));
                } catch (JsonProcessingException exception) {
                    throw new IllegalStateException("题目序列化失败", exception);
                }
                questionMapper.insert(question);
            }
            return new QuestionExtractionResult(materialId, questions.size());
        });
    }

    private List<ExtractedQuestion> findExamples(String text) {
        List<ExtractedQuestion> examples = heuristicQuestionExtractor.extractExamples(text).stream()
                .filter(question -> question.stem().codePoints()
                        .filter(character -> !Character.isWhitespace(character) && !Character.isSpaceChar(character))
                        .limit(MIN_EXAMPLE_STEM_LENGTH)
                        .count() == MIN_EXAMPLE_STEM_LENGTH)
                .toList();
        return examples.size() >= MIN_EXAMPLE_COUNT ? examples : List.of();
    }

    // 题干落在哪个文本块，就用该块的页号与幻灯片号定位原文。
    private static MaterialBlock anchorBlock(List<MaterialBlock> blocks, ExtractedQuestion question) {
        String stem = question.stem();
        if (stem == null || stem.isBlank()) {
            return null;
        }
        String target = stem.strip();
        for (MaterialBlock block : blocks) {
            String text = block.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            if (text.contains(target)) {
                return block;
            }
        }
        // 题干跨块拼接时按首行匹配。
        int newline = target.indexOf('\n');
        if (newline > 0) {
            String firstLine = target.substring(0, newline).strip();
            if (!firstLine.isEmpty()) {
                for (MaterialBlock block : blocks) {
                    if (block.getText() != null && block.getText().contains(firstLine)) {
                        return block;
                    }
                }
            }
        }
        return null;
    }

    public List<Question> listQuestions(Long materialId) {
        validateMaterialId(materialId);
        if (materialMapper.selectById(materialId) == null) {
            throw new MaterialNotFoundException("材料不存在");
        }
        return questionMapper.selectList(Wrappers.<Question>lambdaQuery()
                .eq(Question::getMaterialId, materialId)
                .orderByAsc(Question::getBlockIndex));
    }

    private List<MaterialBlock> listBlocks(Long materialId) {
        return materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .orderByAsc(MaterialBlock::getBlockIndex));
    }

    private static String joinText(List<MaterialBlock> blocks) {
        StringBuilder text = new StringBuilder();
        for (MaterialBlock block : blocks) {
            if (BLOCK_IMAGE.equals(block.getBlockType())) {
                String imageRef = imageRef(block.getText());
                if (imageRef != null && !imageRef.isBlank()) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append("![图片](").append(imageRef).append(')');
                }
                String ocrText = MaterialOcrText.rawOcrText(block);
                if (ocrText != null) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(ocrText);
                }
                continue;
            }
            if (!BLOCK_TITLE.equals(block.getBlockType())
                    && !BLOCK_PARAGRAPH.equals(block.getBlockType())
                    && !BLOCK_TABLE.equals(block.getBlockType())) {
                continue;
            }
            if (block.getText() == null || block.getText().isBlank()) {
                continue;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(block.getText());
        }
        return text.toString();
    }

    private static String imageRef(String metadata) {
        if (metadata == null || metadata.isBlank()) {
            return null;
        }
        try {
            JsonNode image = new ObjectMapper().readTree(metadata);
            String ref = image.path("originalRef").asText(null);
            return ref == null || ref.isBlank() ? image.path("objectKey").asText(null) : ref;
        } catch (IOException exception) {
            return null;
        }
    }

    private byte[] readObject(String objectKey) {
        try (InputStream in = storageProvider.getObject(objectKey)) {
            return in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException("读取材料对象失败", exception);
        }
    }

    private void validateMaterialId(Long materialId) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
    }

    public record QuestionExtractionResult(Long materialId, int questionCount) {
    }
}
