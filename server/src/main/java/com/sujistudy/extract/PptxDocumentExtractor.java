package com.sujistudy.extract;

import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

@Component
public class PptxDocumentExtractor implements DocumentExtractor {

    @Override
    public Extraction extractWithPageCount(InputStream in) {
        try (XMLSlideShow document = new XMLSlideShow(in)) {
            List<ExtractedBlock> blocks = new ArrayList<>();
            List<XSLFSlide> slides = document.getSlides();
            for (int index = 0; index < slides.size(); index++) {
                addBlocks(slides.get(index).getShapes(), index + 1, blocks);
            }
            return new Extraction(blocks, slides.size());
        } catch (IOException | POIXMLException exception) {
            throw new IllegalArgumentException("无法抽取 PPTX，请检查文件是否有效且可读取", exception);
        }
    }

    private void addBlocks(List<XSLFShape> shapes, int slideNo, List<ExtractedBlock> blocks) {
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                addBlocks(group.getShapes(), slideNo, blocks);
            } else if (shape instanceof XSLFPictureShape) {
                blocks.add(new ExtractedBlock("IMAGE", null, slideNo, blocks.size(), ""));
            } else if (shape instanceof XSLFTextShape textShape) {
                String text = textShape.getText().strip();
                if (!text.isEmpty()) {
                    Placeholder placeholder = textShape.getPlaceholder();
                    String blockType = placeholder == Placeholder.TITLE || placeholder == Placeholder.CENTERED_TITLE
                            ? "TITLE" : "PARAGRAPH";
                    blocks.add(new ExtractedBlock(blockType, null, slideNo, blocks.size(), text));
                }
            }
        }
    }
}
