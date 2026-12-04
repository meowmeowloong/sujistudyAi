package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("pack_evidence")
public class PackEvidence {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("point_id")
    private Long pointId;
    @TableField("ev_type")
    private String evType;
    @TableField("locator_json")
    private String locatorJson;
    @TableField("snippet")
    private String snippet;
    @TableField("status")
    private String status;
    @TableField("reason")
    private String reason;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getPointId() {
        return pointId;
    }

    public void setPointId(Long pointId) {
        this.pointId = pointId;
    }

    public String getEvType() {
        return evType;
    }

    public void setEvType(String evType) {
        this.evType = evType;
    }

    public String getLocatorJson() {
        return locatorJson;
    }

    public void setLocatorJson(String locatorJson) {
        this.locatorJson = locatorJson;
    }

    public String getSnippet() {
        return snippet;
    }

    public void setSnippet(String snippet) {
        this.snippet = snippet;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
