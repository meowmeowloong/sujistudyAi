package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sujistudy.model.MaterialType;

import java.time.LocalDateTime;

@TableName("question")
public class Question {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("material_id")
    private Long materialId;
    @TableField("source_type")
    private MaterialType sourceType;
    @TableField("question_no")
    private String questionNo;
    @TableField("question_type")
    private String questionType;
    private String section;
    private String stem;
    @TableField("options_json")
    private String optionsJson;
    private String answer;
    @TableField("image_refs_json")
    private String imageRefsJson;
    @TableField("page_no")
    private Integer pageNo;
    @TableField("slide_no")
    private Integer slideNo;
    @TableField("block_index")
    private Integer blockIndex;
    @TableField("created_at")
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getMaterialId() {
        return materialId;
    }

    public void setMaterialId(Long materialId) {
        this.materialId = materialId;
    }

    public MaterialType getSourceType() {
        return sourceType;
    }

    public void setSourceType(MaterialType sourceType) {
        this.sourceType = sourceType;
    }

    public String getQuestionNo() {
        return questionNo;
    }

    public void setQuestionNo(String questionNo) {
        this.questionNo = questionNo;
    }

    public String getQuestionType() {
        return questionType;
    }

    public void setQuestionType(String questionType) {
        this.questionType = questionType;
    }

    public String getSection() {
        return section;
    }

    public void setSection(String section) {
        this.section = section;
    }

    public String getStem() {
        return stem;
    }

    public void setStem(String stem) {
        this.stem = stem;
    }

    public String getOptionsJson() {
        return optionsJson;
    }

    public void setOptionsJson(String optionsJson) {
        this.optionsJson = optionsJson;
    }

    public String getAnswer() {
        return answer;
    }

    public void setAnswer(String answer) {
        this.answer = answer;
    }

    public String getImageRefsJson() {
        return imageRefsJson;
    }

    public void setImageRefsJson(String imageRefsJson) {
        this.imageRefsJson = imageRefsJson;
    }

    public Integer getPageNo() {
        return pageNo;
    }

    public void setPageNo(Integer pageNo) {
        this.pageNo = pageNo;
    }

    public Integer getSlideNo() {
        return slideNo;
    }

    public void setSlideNo(Integer slideNo) {
        this.slideNo = slideNo;
    }

    public Integer getBlockIndex() {
        return blockIndex;
    }

    public void setBlockIndex(Integer blockIndex) {
        this.blockIndex = blockIndex;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
