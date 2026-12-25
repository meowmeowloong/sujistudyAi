package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sujistudy.model.MaterialType;

import java.time.LocalDateTime;

@TableName("material")
public class Material {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("user_id")
    private Long userId;
    @TableField("title")
    private String title;
    @TableField("material_type")
    private MaterialType materialType;
    @TableField("object_key")
    private String objectKey;
    @TableField("duration_sec")
    private Integer durationSec;
    @TableField("page_count")
    private Integer pageCount;
    @TableField("status")
    private String status;
    @TableField("preprocess_stage")
    private String preprocessStage;
    @TableField("preprocess_error")
    private String preprocessError;
    @TableField("preprocess_attempt")
    private Integer preprocessAttempt;
    @TableField("ocr_pages_spec")
    private String ocrPagesSpec;
    @TableField("local_source_path")
    private String localSourcePath;
    @TableField("created_at")
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public MaterialType getMaterialType() {
        return materialType;
    }

    public void setMaterialType(MaterialType materialType) {
        this.materialType = materialType;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public Integer getDurationSec() {
        return durationSec;
    }

    public void setDurationSec(Integer durationSec) {
        this.durationSec = durationSec;
    }

    public Integer getPageCount() {
        return pageCount;
    }

    public void setPageCount(Integer pageCount) {
        this.pageCount = pageCount;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPreprocessStage() {
        return preprocessStage;
    }

    public void setPreprocessStage(String preprocessStage) {
        this.preprocessStage = preprocessStage;
    }

    public String getPreprocessError() {
        return preprocessError;
    }

    public void setPreprocessError(String preprocessError) {
        this.preprocessError = preprocessError;
    }

    public Integer getPreprocessAttempt() {
        return preprocessAttempt;
    }

    public void setPreprocessAttempt(Integer preprocessAttempt) {
        this.preprocessAttempt = preprocessAttempt;
    }

    public String getOcrPagesSpec() {
        return ocrPagesSpec;
    }

    public void setOcrPagesSpec(String ocrPagesSpec) {
        this.ocrPagesSpec = ocrPagesSpec;
    }

    public String getLocalSourcePath() {
        return localSourcePath;
    }

    public void setLocalSourcePath(String localSourcePath) {
        this.localSourcePath = localSourcePath;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
