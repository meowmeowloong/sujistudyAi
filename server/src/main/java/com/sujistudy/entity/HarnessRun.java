package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("harness_run")
public class HarnessRun {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("user_id")
    private Long userId;
    @TableField("run_id")
    private String runId;
    @TableField("status")
    private String status;
    @TableField("material_ids")
    private String materialIds;
    @TableField("failed_role")
    private String failedRole;
    @TableField("force_fail_batch")
    private Boolean forceFailBatch;
    @TableField("attempts")
    private Integer attempts;
    @TableField("force_fail_role")
    private String forceFailRole;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("finished_at")
    private LocalDateTime finishedAt;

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

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getMaterialIds() {
        return materialIds;
    }

    public void setMaterialIds(String materialIds) {
        this.materialIds = materialIds;
    }

    public String getFailedRole() {
        return failedRole;
    }

    public void setFailedRole(String failedRole) {
        this.failedRole = failedRole;
    }

    public Boolean getForceFailBatch() {
        return forceFailBatch;
    }

    public void setForceFailBatch(Boolean forceFailBatch) {
        this.forceFailBatch = forceFailBatch;
    }

    public Integer getAttempts() {
        return attempts;
    }

    public void setAttempts(Integer attempts) {
        this.attempts = attempts;
    }

    public String getForceFailRole() {
        return forceFailRole;
    }

    public void setForceFailRole(String forceFailRole) {
        this.forceFailRole = forceFailRole;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }
}
