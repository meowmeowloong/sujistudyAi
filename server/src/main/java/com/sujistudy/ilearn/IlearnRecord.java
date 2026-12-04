package com.sujistudy.ilearn;

public record IlearnRecord(
        String id,
        String resourceId,
        String title,
        String teacherName,
        String courseName,
        String currentDate,
        String currentWeek,
        String timeRange,
        String videoTimes,
        String roomName
) {
}
