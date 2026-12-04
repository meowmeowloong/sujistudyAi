package com.sujistudy.ilearn;

import com.sujistudy.entity.Material;

public record ImportLectureResult(
        Material material,
        boolean subtitleImported,
        String perspective
) {
}
