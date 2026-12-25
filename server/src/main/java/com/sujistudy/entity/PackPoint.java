package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("pack_point")
public class PackPoint {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("pack_id")
    private Long packId;
    @TableField("section")
    private String section;
    @TableField("point_name")
    private String pointName;
    @TableField("conclusion")
    private String conclusion;
    @TableField("status")
    private String status;
    @TableField("order_index")
    private Integer orderIndex;
    @TableField("exam_paper_hits")
    private Integer examPaperHits = 0;
    @TableField("past_exam_hits")
    private Integer pastExamHits = 0;
    @TableField("total_question_hits")
    private Integer totalQuestionHits = 0;
    @TableField("exam_heat_score")
    private Double examHeatScore = 0.0;
    @TableField("exam_years_json")
    private String examYearsJson = null;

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

    public String getSection() {
        return section;
    }

    public void setSection(String section) {
        this.section = section;
    }

    public String getPointName() {
        return pointName;
    }

    public void setPointName(String pointName) {
        this.pointName = pointName;
    }

    public String getConclusion() {
        return conclusion;
    }

    public void setConclusion(String conclusion) {
        this.conclusion = conclusion;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getOrderIndex() {
        return orderIndex;
    }

    public void setOrderIndex(Integer orderIndex) {
        this.orderIndex = orderIndex;
    }

    public Integer getExamPaperHits() {
        return examPaperHits;
    }

    public void setExamPaperHits(Integer examPaperHits) {
        this.examPaperHits = examPaperHits;
    }

    public Integer getPastExamHits() {
        return pastExamHits;
    }

    public void setPastExamHits(Integer pastExamHits) {
        this.pastExamHits = pastExamHits;
    }

    public Integer getTotalQuestionHits() {
        return totalQuestionHits;
    }

    public void setTotalQuestionHits(Integer totalQuestionHits) {
        this.totalQuestionHits = totalQuestionHits;
    }

    public Double getExamHeatScore() {
        return examHeatScore;
    }

    public void setExamHeatScore(Double examHeatScore) {
        this.examHeatScore = examHeatScore;
    }

    public String getExamYearsJson() {
        return examYearsJson;
    }

    public void setExamYearsJson(String examYearsJson) {
        this.examYearsJson = examYearsJson;
    }
}
