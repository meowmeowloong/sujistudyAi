package com.sujistudy.storage;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

public interface StorageProvider {

    // 最终对象名依赖上传编号时，初始化可传入 null，合并时再传入最终对象名。
    String initMultipart(String objectKey);

    void uploadPart(String uploadId, int partNo, InputStream in, long size, String contentType);

    void putObject(String objectKey, InputStream in, long size, String contentType);

    String complete(String uploadId, String objectKey, int totalParts);

    // 对象流由调用方关闭。
    InputStream getObject(String objectKey);

    // 对象字节数，用于响应的 Content-Length 与 Content-Range。
    long objectSize(String objectKey);

    // 从 offset 开始的 length 字节，调用方负责关闭。offset 从 0 计，length 必须为正。
    InputStream getObject(String objectKey, long offset, long length);

    // 分片号按升序返回。
    List<Integer> listParts(String uploadId);

    default long uploadedPartsSize(String uploadId) {
        return 0L;
    }

    default void deleteObject(String objectKey) {
    }

    default void deleteByPrefix(String prefix) {
    }

    // 放弃未合并的上传会话，清理已写入的分片。
    default void abortMultipart(String uploadId) {
    }

    // 返回用于内部反代直连的对象路径（/<bucket>/<objectKey>），不支持直连时返回 null。
    default String internalPath(String objectKey) {
        return null;
    }

    // 返回带短效只读签名的对象下载地址，不支持预签名时返回 null。
    default String presignedGetUrl(String objectKey, Duration expiry) {
        return null;
    }

    // 返回分片短效预签名 PUT 地址，不支持或未开启直传时返回空。
    default Optional<String> presignPartUrl(String uploadId, int partNo, Duration expiry) {
        return Optional.empty();
    }

    // 返回带短效签名查询串的内部直连路径（/<bucket>/<objectKey>?...），不支持预签名时回退 internalPath。
    default String internalPresignedPath(String objectKey, Duration expiry) {
        String presignedUrl = presignedGetUrl(objectKey, expiry);
        if (presignedUrl != null && !presignedUrl.isBlank()) {
            URI uri = URI.create(presignedUrl);
            String rawPath = uri.getRawPath();
            if (rawPath != null && !rawPath.isBlank()) {
                String rawQuery = uri.getRawQuery();
                return rawQuery != null && !rawQuery.isBlank() ? rawPath + "?" + rawQuery : rawPath;
            }
        }
        return internalPath(objectKey);
    }
}
