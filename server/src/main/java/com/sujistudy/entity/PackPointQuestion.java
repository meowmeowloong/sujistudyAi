package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("pack_point_question")
public class PackPointQuestion {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("pack_id")
    private Long packId;
    @TableField("point_id")
    private Long pointId;
    @TableField("material_id")
    private Long materialId;
    @TableField("question_id")
    private Long questionId;
    @TableField("source_type")
    private String sourceType;
    @TableField("year_tag")
    private String yearTag;
    @TableField("is_repeat_stem")
    private Boolean isRepeatStem = false;
    @TableField("match_reason")
    private String matchReason;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getPackId() {
        return packId;
    }

    public void setPackId(Long packId) {
        this.packId = packId;
    }

    public Long getPointId() {
        return pointId;
    }

    public void setPointId(Long pointId) {
        this.pointId = pointId;
    }

    public Long getMaterialId() {
        return materialId;
    }

    public void setMaterialId(Long materialId) {
        this.materialId = materialId;
    }

    public Long getQuestionId() {
        return questionId;
    }

    public void setQuestionId(Long questionId) {
        this.questionId = questionId;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public String getYearTag() {
        return yearTag;
    }

    public void setYearTag(String yearTag) {
        this.yearTag = yearTag;
    }

    public Boolean getIsRepeatStem() {
        return isRepeatStem;
    }

    public void setIsRepeatStem(Boolean isRepeatStem) {
        this.isRepeatStem = isRepeatStem;
    }

    public String getMatchReason() {
        return matchReason;
    }

    public void setMatchReason(String matchReason) {
        this.matchReason = matchReason;
    }
}
