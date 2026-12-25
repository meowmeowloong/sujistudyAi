package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("video_emphasis_item")
public class VideoEmphasisItem {

    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("emphasis_id")
    private Long emphasisId;
    @TableField("seq")
    private Integer seq;
    @TableField("category")
    private String category;
    @TableField("summary")
    private String summary;
    @TableField("quote_text")
    private String quoteText;
    @TableField("matched_keywords")
    private String matchedKeywords;
    @TableField("start_ms")
    private Long startMs;
    @TableField("end_ms")
    private Long endMs;
    @TableField("segment_ids")
    private String segmentIds;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getEmphasisId() {
        return emphasisId;
    }

    public void setEmphasisId(Long emphasisId) {
        this.emphasisId = emphasisId;
    }

    public Integer getSeq() {
        return seq;
    }

    public void setSeq(Integer seq) {
        this.seq = seq;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getQuoteText() {
        return quoteText;
    }

    public void setQuoteText(String quoteText) {
        this.quoteText = quoteText;
    }

    public String getMatchedKeywords() {
        return matchedKeywords;
    }

    public void setMatchedKeywords(String matchedKeywords) {
        this.matchedKeywords = matchedKeywords;
    }

    public Long getStartMs() {
        return startMs;
    }

    public void setStartMs(Long startMs) {
        this.startMs = startMs;
    }

    public Long getEndMs() {
        return endMs;
    }

    public void setEndMs(Long endMs) {
        this.endMs = endMs;
    }

    public String getSegmentIds() {
        return segmentIds;
    }

    public void setSegmentIds(String segmentIds) {
        this.segmentIds = segmentIds;
    }
}
