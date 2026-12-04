package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.image.ImageTextRecognizer;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.model.MaterialType;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class PptxImageTextService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PptxImageTextService.class);
    private static final String BLOCK_IMAGE = "IMAGE";
    private static final String BLOCK_PARAGRAPH = "PARAGRAPH";
    private static final int MAX_IMAGES = 40;
    private static final double MIN_WIDTH_RATIO = 0.25;
    private static final double MIN_AREA_RATIO = 0.10;

    private final MaterialBlockMapper materialBlockMapper;
    private final ImageTextRecognizer imageTextRecognizer;

    public PptxImageTextService(MaterialBlockMapper materialBlockMapper, ImageTextRecognizer imageTextRecognizer) {
        this.materialBlockMapper = materialBlockMapper;
        this.imageTextRecognizer = imageTextRecognizer;
    }

    public int recognize(Long materialId, byte[] pptx, MaterialType type) {
        if (type != MaterialType.PAST_EXAM || materialId == null || pptx == null || pptx.length == 0) {
            return 0;
        }
        List<MaterialBlock> imageBlocks = materialBlockMapper.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, BLOCK_IMAGE)
                .orderByAsc(MaterialBlock::getBlockIndex));
        if (imageBlocks.isEmpty()) {
            return 0;
        }
        Map<Integer, List<MaterialBlock>> blocksBySlide = new HashMap<>();
        for (MaterialBlock block : imageBlocks) {
            Integer slideNo = block.getSlideNo();
            if (slideNo == null) {
                continue;
            }
            blocksBySlide.computeIfAbsent(slideNo, key -> new ArrayList<>()).add(block);
        }

        int recognized = 0;
        int attempted = 0;
        try (XMLSlideShow document = new XMLSlideShow(new ByteArrayInputStream(pptx))) {
            Dimension pageSize = document.getPageSize();
            List<XSLFSlide> slides = document.getSlides();
            for (int index = 0; index < slides.size(); index++) {
                List<MaterialBlock> slideBlocks = blocksBySlide.get(index + 1);
                if (slideBlocks == null) {
                    continue;
                }
                List<XSLFPictureShape> pictures = new ArrayList<>();
                collectPictures(slides.get(index).getShapes(), pictures);
                // 已识别的块会改成 PARAGRAPH，剩余 IMAGE 块数可能少于图片数；数量不等时无法按序配对，整页跳过避免题号错位。
                if (pictures.size() != slideBlocks.size()) {
                    LOGGER.warn("材料 {} 第 {} 页图片数 {} 与图片块数 {} 不一致，跳过该页",
                            materialId, index + 1, pictures.size(), slideBlocks.size());
                    continue;
                }
                for (int pair = 0; pair < pictures.size(); pair++) {
                    XSLFPictureShape picture = pictures.get(pair);
                    if (!isLargeEnough(picture, pageSize)) {
                        continue;
                    }
                    MaterialBlock block = slideBlocks.get(pair);
                    if (block.getText() != null && !block.getText().isBlank()) {
                        continue;
                    }
                    if (attempted >= MAX_IMAGES) {
                        LOGGER.warn("材料 {} 图片题干超过 {} 张识别上限，其余图片跳过", materialId, MAX_IMAGES);
                        return recognized;
                    }
                    attempted++;
                    try {
                        Optional<String> text = imageTextRecognizer.recognize(
                                picture.getPictureData().getData(),
                                picture.getPictureData().getContentType());
                        if (text.isEmpty()) {
                            LOGGER.warn("材料 {} 第 {} 页第 {} 张图片未识别出题干", materialId, index + 1, pair + 1);
                            continue;
                        }
                        block.setText(text.get());
                        block.setBlockType(BLOCK_PARAGRAPH);
                        materialBlockMapper.updateById(block);
                        recognized++;
                    } catch (RuntimeException exception) {
                        LOGGER.warn("材料 {} 第 {} 页第 {} 张图片题干识别失败，保留空块",
                                materialId, index + 1, pair + 1, exception);
                    }
                }
            }
        } catch (IOException | POIXMLException exception) {
            LOGGER.warn("材料 {} 重新读取 PPTX 失败，跳过图片题干识别", materialId, exception);
        }
        return recognized;
    }

    private void collectPictures(List<XSLFShape> shapes, List<XSLFPictureShape> pictures) {
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                collectPictures(group.getShapes(), pictures);
            } else if (shape instanceof XSLFPictureShape picture) {
                pictures.add(picture);
            }
        }
    }

    private static boolean isLargeEnough(XSLFPictureShape picture, Dimension pageSize) {
        Rectangle2D anchor = picture.getAnchor();
        if (anchor == null || anchor.getWidth() <= 0 || anchor.getHeight() <= 0) {
            return false;
        }
        double pageWidth = pageSize.getWidth();
        double pageHeight = pageSize.getHeight();
        if (pageWidth <= 0 || pageHeight <= 0) {
            return false;
        }
        return anchor.getWidth() >= pageWidth * MIN_WIDTH_RATIO
                || anchor.getWidth() * anchor.getHeight() >= pageWidth * pageHeight * MIN_AREA_RATIO;
    }
}
