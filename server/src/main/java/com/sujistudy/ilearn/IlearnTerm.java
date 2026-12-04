package com.sujistudy.ilearn;

public record IlearnTerm(
        String id,
        String year,
        String num,
        String name,
        String label,
        boolean selected
) {
}
