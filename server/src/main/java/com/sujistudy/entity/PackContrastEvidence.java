package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("pack_contrast_evidence")
public class PackContrastEvidence {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("contrast_id")
    private Long contrastId;
    private String side;
    @TableField("ev_type")
    private String evType;
    @TableField("locator_json")
    private String locatorJson;
    private String snippet;
    private String status;
    private String reason;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getContrastId() {
        return contrastId;
    }

    public void setContrastId(Long contrastId) {
        this.contrastId = contrastId;
    }

    public String getSide() {
        return side;
    }

    public void setSide(String side) {
        this.side = side;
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
