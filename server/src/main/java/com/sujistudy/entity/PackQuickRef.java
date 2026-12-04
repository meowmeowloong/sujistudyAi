package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("pack_quick_ref")
public class PackQuickRef {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("pack_id")
    private Long packId;
    private String content;
    @TableField("ev_type")
    private String evType;
    @TableField("locator_json")
    private String locatorJson;
    @TableField("order_index")
    private Integer orderIndex;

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

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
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

    public Integer getOrderIndex() {
        return orderIndex;
    }

    public void setOrderIndex(Integer orderIndex) {
        this.orderIndex = orderIndex;
    }
}
