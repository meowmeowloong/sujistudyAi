package com.sujistudy.rag;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

public record SparseVector(List<Integer> indices, List<Float> values) {

    public SparseVector {
        indices = indices == null ? List.of() : List.copyOf(indices);
        values = values == null ? List.of() : List.copyOf(values);
        if (indices.size() != values.size()) {
            throw new IllegalArgumentException("稀疏向量的索引和权重数量不一致");
        }
    }

    public SparseVector(int[] indices, float[] values) {
        this(toList(indices), toList(values));
    }

    public static SparseVector empty() {
        return new SparseVector(List.of(), List.of());
    }

    @JsonIgnore
    public boolean isEmpty() {
        return indices.isEmpty();
    }

    public int size() {
        return indices.size();
    }

    private static List<Integer> toList(int[] values) {
        if (values == null) {
            return List.of();
        }
        return java.util.Arrays.stream(values).boxed().toList();
    }

    private static List<Float> toList(float[] values) {
        if (values == null) {
            return List.of();
        }
        java.util.List<Float> result = new java.util.ArrayList<>(values.length);
        for (float value : values) {
            result.add(value);
        }
        return result;
    }
}
