package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("assistant_session")
public class AssistantSession {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;
    @TableField("run_id")
    private String runId;
    @TableField("user_id")
    private Long userId;
    private String title;
    @TableField("message_count")
    private Integer messageCount;
    @TableField("session_summary")
    private String sessionSummary;
    @TableField("summary_up_to_msg_id")
    private Long summaryUpToMsgId;
    @TableField("parent_session_id")
    private String parentSessionId;
    @TableField("branch_up_to_msg_id")
    private Long branchUpToMsgId;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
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

    public Integer getMessageCount() {
        return messageCount;
    }

    public void setMessageCount(Integer messageCount) {
        this.messageCount = messageCount;
    }

    public String getSessionSummary() {
        return sessionSummary;
    }

    public void setSessionSummary(String sessionSummary) {
        this.sessionSummary = sessionSummary;
    }

    public Long getSummaryUpToMsgId() {
        return summaryUpToMsgId;
    }

    public void setSummaryUpToMsgId(Long summaryUpToMsgId) {
        this.summaryUpToMsgId = summaryUpToMsgId;
    }

    public String getParentSessionId() {
        return parentSessionId;
    }

    public void setParentSessionId(String parentSessionId) {
        this.parentSessionId = parentSessionId;
    }

    public Long getBranchUpToMsgId() {
        return branchUpToMsgId;
    }

    public void setBranchUpToMsgId(Long branchUpToMsgId) {
        this.branchUpToMsgId = branchUpToMsgId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
