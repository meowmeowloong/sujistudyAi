package com.sujistudy.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;

@TableName("ilearn_session")
public class IlearnSession {

    @TableId(value = "user_id", type = IdType.INPUT)
    private Long userId;
    @TableField("student_name")
    private String studentName;
    @TableField("student_no")
    private String studentNo;
    @TableField("school_name")
    private String schoolName;
    @TableField("cookies_cipher")
    @JsonIgnore
    private String cookiesCipher;
    @TableField("updated_at")
    private LocalDateTime updatedAt;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getStudentName() {
        return studentName;
    }

    public void setStudentName(String studentName) {
        this.studentName = studentName;
    }

    public String getStudentNo() {
        return studentNo;
    }

    public void setStudentNo(String studentNo) {
        this.studentNo = studentNo;
    }

    public String getSchoolName() {
        return schoolName;
    }

    public void setSchoolName(String schoolName) {
        this.schoolName = schoolName;
    }

    public String getCookiesCipher() {
        return cookiesCipher;
    }

    public void setCookiesCipher(String cookiesCipher) {
        this.cookiesCipher = cookiesCipher;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
