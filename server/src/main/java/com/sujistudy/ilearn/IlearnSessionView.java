package com.sujistudy.ilearn;

public record IlearnSessionView(
        boolean connected,
        String studentName,
        String studentNo,
        String schoolName,
        String updatedAt
) {
    public static IlearnSessionView disconnected() {
        return new IlearnSessionView(false, null, null, null, null);
    }
}
