package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.storage.StorageProvider;
import jakarta.annotation.PreDestroy;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

@Service
public class PdfPageRenderService {

    private static final String IMAGE_BLOCK = "IMAGE";
    private static final String OBJECT_KEY_MARKER = "objectKey";
    private static final String[] NON_PDF_EXTENSIONS = {
            ".pptx", ".docx", ".md", ".markdown", ".txt", ".zip",
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp"};
    private static final Logger LOGGER = LoggerFactory.getLogger(PdfPageRenderService.class);

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final ExecutorService workers;

    @Autowired
    public PdfPageRenderService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                StorageProvider storageProvider) {
        this(materialMapper, materialBlockMapper, storageProvider,
                Executors.newSingleThreadExecutor(new CustomizableThreadFactory("pdf-page-render-")));
    }

    PdfPageRenderService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                        StorageProvider storageProvider, ExecutorService workers) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.workers = workers;
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }

    @Transactional
    public PageRenderResult renderPages(Long materialId) {
        return renderPagesNow(materialId);
    }

    // 自动渲染走这里：不经事务代理，逐页写入后立即提交，不占长事务。
    private PageRenderResult renderPagesNow(Long materialId) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new ExtractionService.MaterialNotFoundException("材料不存在，请先完成上传");
        }
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        byte[] bytes;
        try (InputStream in = storageProvider.getObject(objectKey)) {
            bytes = in.readAllBytes();
        } catch (IOException exception) {
            throw new IllegalStateException("读取 PDF 失败", exception);
        }
        if (!(bytes.length >= 4 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F')) {
            throw new IllegalArgumentException("该材料不是 PDF");
        }

        try (RandomAccessReadBuffer source = new RandomAccessReadBuffer(bytes);
             PDDocument document = Loader.loadPDF(source)) {
            PDFRenderer renderer = new PDFRenderer(document);
            int pageCount = document.getNumberOfPages();
            List<MaterialBlock> existingBlocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, materialId)
                    .eq(MaterialBlock::getBlockType, "IMAGE")
                    .orderByAsc(MaterialBlock::getBlockIndex));
            if (existingBlocks == null) {
                existingBlocks = List.of();
            }
            Map<Integer, MaterialBlock> existingByPage = new LinkedHashMap<>();
            int maxBlockIndex = -1;
            for (MaterialBlock existing : existingBlocks) {
                if (existing == null) {
                    continue;
                }
                if (existing.getBlockIndex() != null) {
                    maxBlockIndex = Math.max(maxBlockIndex, existing.getBlockIndex());
                }
                if (existing.getPageNo() != null) {
                    existingByPage.putIfAbsent(existing.getPageNo(), existing);
                }
            }
            int nextBlockIndex = maxBlockIndex + 1;
            ObjectMapper objectMapper = new ObjectMapper();
            for (int i = 0; i < pageCount; i++) {
                int pageNo = i + 1;
                MaterialBlock existing = existingByPage.get(pageNo);
                if (existing != null) {
                    String existingObjectKey = existingObjectKey(existing.getText());
                    if (existingObjectKey != null && objectExists(existingObjectKey)) {
                        continue;
                    }
                }
                BufferedImage image = renderer.renderImageWithDPI(i, 150);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(image, "png", out);
                byte[] png = out.toByteArray();
                String key = "materials/" + materialId + "/pages/page-" + pageNo + ".png";
                storageProvider.putObject(key, new ByteArrayInputStream(png), png.length, "image/png");

                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("pageNo", pageNo);
                metadata.put("objectKey", key);
                metadata.put("width", image.getWidth());
                metadata.put("height", image.getHeight());
                metadata.put("sizeBytes", png.length);
                String serialized;
                try {
                    serialized = objectMapper.writeValueAsString(metadata);
                } catch (JsonProcessingException exception) {
                    throw new IllegalStateException("页面元数据序列化失败", exception);
                }

                if (existing != null) {
                    existing.setText(serialized);
                    materialBlockMapper.updateById(existing);
                    continue;
                }
                MaterialBlock block = new MaterialBlock();
                block.setMaterialId(materialId);
                block.setBlockType("IMAGE");
                block.setPageNo(pageNo);
                block.setBlockIndex(nextBlockIndex++);
                block.setText(serialized);
                materialBlockMapper.insert(block);
            }

            Material update = new Material();
            update.setId(materialId);
            update.setPageCount(pageCount);
            materialMapper.updateById(update);
            return new PageRenderResult(materialId, pageCount);
        } catch (IOException exception) {
            throw new IllegalArgumentException("无法渲染 PDF，请检查文件是否有效", exception);
        }
    }

    private String existingObjectKey(String metadata) {
        if (metadata == null || metadata.isBlank()) {
            return null;
        }
        try {
            JsonNode objectKey = new ObjectMapper().readTree(metadata.strip()).path("objectKey");
            return objectKey.isTextual() && !objectKey.textValue().isBlank() ? objectKey.textValue().strip() : null;
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private boolean objectExists(String objectKey) {
        try {
            return storageProvider.objectSize(objectKey) >= 0;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    // 解析完成后异步出图，失败只记录日志，不影响上传与解析结果。
    public void renderPagesAsync(Long materialId) {
        if (materialId == null || materialId <= 0) {
            return;
        }
        try {
            workers.execute(() -> renderIfNeeded(materialId));
        } catch (RejectedExecutionException exception) {
            LOGGER.warn("材料 {} 页面渲染任务提交失败", materialId, exception);
        }
    }

    private void renderIfNeeded(Long materialId) {
        try {
            if (!needsPageRender(materialId)) {
                return;
            }
            // 自动渲染不走事务代理，避免耗时出图占住长事务。
            PageRenderResult result = renderPagesNow(materialId);
            LOGGER.info("材料 {} 自动渲染 {} 页完成", materialId, result.pageCount());
        } catch (RuntimeException exception) {
            LOGGER.warn("材料 {} 自动渲染页面失败", materialId, exception);
        }
    }

    // 上传解析后自动渲染前先判断，避免对已渲染材料重复出图。
    public boolean needsPageRender(Long materialId) {
        if (materialId == null || materialId <= 0) {
            return false;
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            return false;
        }
        Integer pageCount = material.getPageCount();
        if (pageCount == null || pageCount <= 0) {
            return false;
        }
        if (!looksLikePdf(material)) {
            return false;
        }
        return renderedPageCount(materialId) < pageCount;
    }

    // 已写入 objectKey 元数据的 IMAGE 块数量即已渲染页面数。
    public int renderedPageCount(Long materialId) {
        Long count = materialBlockMapper.selectCount(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, IMAGE_BLOCK)
                .like(MaterialBlock::getText, OBJECT_KEY_MARKER));
        return count == null ? 0 : count.intValue();
    }

    private boolean looksLikePdf(Material material) {
        String objectKey = material.getObjectKey();
        // 压缩包解出的 Markdown 等已知非 PDF 对象直接跳过。
        if (endsWithAny(objectKey, NON_PDF_EXTENSIONS)) {
            return false;
        }
        if (endsWithPdf(objectKey) || endsWithPdf(material.getTitle())) {
            return true;
        }
        if (endsWithAny(material.getTitle(), NON_PDF_EXTENSIONS) || objectKey == null || objectKey.isBlank()) {
            return false;
        }
        try (InputStream in = storageProvider.getObject(objectKey, 0L, 4L)) {
            if (in == null) {
                return false;
            }
            byte[] head = in.readNBytes(4);
            return head.length == 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F';
        } catch (IOException | RuntimeException exception) {
            return false;
        }
    }

    private static boolean endsWithAny(String value, String[] suffixes) {
        if (value == null) {
            return false;
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        for (String suffix : suffixes) {
            if (normalized.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean endsWithPdf(String value) {
        return value != null && value.strip().toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    public record PageRenderResult(Long materialId, int pageCount) {
    }
}
