package com.sujistudy.service;

public class DuplicateMaterialException extends RuntimeException {

    private final Long materialId;

    public DuplicateMaterialException(Long materialId) {
        super("该材料已上传，无需重复导入");
        this.materialId = materialId;
    }

    public Long getMaterialId() {
        return materialId;
    }
}
