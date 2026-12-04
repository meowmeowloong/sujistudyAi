package com.sujistudy.ilearn;

public record IlearnCourse(
        String id,
        String classId,
        String courseId,
        String courseName,
        String teacherName,
        String termId,
        String weekTime,
        String schoolName
) {
}
