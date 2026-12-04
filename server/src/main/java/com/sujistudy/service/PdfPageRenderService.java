package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.storage.StorageProvider;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class PdfPageRenderService {

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;

    public PdfPageRenderService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                StorageProvider storageProvider) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
    }

    @Transactional
    public PageRenderResult renderPages(Long materialId) {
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
            materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, materialId)
                    .eq(MaterialBlock::getBlockType, "IMAGE"));

            ObjectMapper objectMapper = new ObjectMapper();
            for (int i = 0; i < pageCount; i++) {
                int pageNo = i + 1;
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

                MaterialBlock block = new MaterialBlock();
                block.setMaterialId(materialId);
                block.setBlockType("IMAGE");
                block.setPageNo(pageNo);
                block.setBlockIndex(i);
                try {
                    block.setText(objectMapper.writeValueAsString(metadata));
                } catch (JsonProcessingException exception) {
                    throw new IllegalStateException("页面元数据序列化失败", exception);
                }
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

    public record PageRenderResult(Long materialId, int pageCount) {
    }
}
