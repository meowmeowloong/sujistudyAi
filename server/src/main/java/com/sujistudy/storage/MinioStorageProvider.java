package com.sujistudy.storage;

import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import io.minio.http.Method;
import io.minio.messages.DeleteError;
import io.minio.messages.DeleteObject;
import io.minio.messages.Item;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

@Component
@Profile("!desktop")
public class MinioStorageProvider implements StorageProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(MinioStorageProvider.class);
    private static final Pattern PART_NUMBER = Pattern.compile("[1-9][0-9]{0,9}");

    private final MinioClient client;
    private final MinioClient presignClient;
    private final String bucket;
    private final boolean presignEnabled;

    @Autowired
    public MinioStorageProvider(MinioClient client, @Value("${SUJISTUDY_MINIO_BUCKET}") String bucket,
                                @Value("${SUJISTUDY_UPLOAD_PRESIGN_ENABLED:true}") boolean presignEnabled,
                                @Value("${SUJISTUDY_MINIO_ACCESS_KEY:}") String accessKey,
                                @Value("${SUJISTUDY_MINIO_SECRET_KEY:}") String secretKey,
                                @Value("${SUJISTUDY_MINIO_PUBLIC_ENDPOINT:}") String publicEndpoint) {
        this(client, bucket, presignEnabled, buildPresignClient(client, publicEndpoint, accessKey, secretKey));
    }

    public MinioStorageProvider(MinioClient client, @Value("${SUJISTUDY_MINIO_BUCKET}") String bucket) {
        this(client, bucket, true, client);
    }

    private MinioStorageProvider(MinioClient client, String bucket, boolean presignEnabled, MinioClient presignClient) {
        this.client = client;
        this.bucket = bucket;
        this.presignEnabled = presignEnabled;
        this.presignClient = presignClient;
    }

    private static MinioClient buildPresignClient(MinioClient baseClient, String publicEndpoint,
                                                  String accessKey, String secretKey) {
        if (publicEndpoint == null || publicEndpoint.isBlank()) {
            return baseClient;
        }
        if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException("配置 SUJISTUDY_MINIO_PUBLIC_ENDPOINT 时必须同时配置 MinIO 访问凭据");
        }
        return MinioClient.builder()
                .endpoint(publicEndpoint.trim())
                // 公网反代域名固定使用 MinIO 默认区域，避免签发前访问公网查询桶区域。
                .region("us-east-1")
                .credentials(accessKey, secretKey)
                .build();
    }

    @PostConstruct
    void ensureBucket() {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                createBucket();
            }
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("初始化 MinIO 存储桶失败", exception);
        }
    }

    private void createBucket() throws MinioException, IOException, GeneralSecurityException {
        try {
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
        } catch (ErrorResponseException exception) {
            if (!"BucketAlreadyOwnedByYou".equals(exception.errorResponse().code())) {
                throw exception;
            }
        }
    }

    @Override
    public String initMultipart(String objectKey) {
        return UUID.randomUUID().toString();
    }

    @Override
    public void uploadPart(String uploadId, int partNo, InputStream in, long size, String contentType) {
        String type = contentType == null || contentType.isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE : contentType;
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(partKey(uploadId, partNo))
                    .stream(in, size, -1)
                    .contentType(type)
                    .build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("写入 MinIO 分片失败", exception);
        }
    }

    @Override
    public void putObject(String objectKey, InputStream in, long size, String contentType) {
        String type = contentType == null || contentType.isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE : contentType;
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(in, size, -1)
                    .contentType(type)
                    .build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("写入 MinIO 对象失败", exception);
        }
    }

    @Override
    public String complete(String uploadId, String objectKey, int totalParts) {
        List<ComposeSource> sources = IntStream.rangeClosed(1, totalParts)
                .mapToObj(partNo -> ComposeSource.builder()
                        .bucket(bucket)
                        .object(partKey(uploadId, partNo))
                        .build())
                .toList();
        try {
            // MinIO 校验除最后一片外每个分片至少为 5 MiB。
            client.composeObject(ComposeObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .sources(sources)
                    .build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("合并 MinIO 分片失败", exception);
        }

        // 数据库提交前保留分片，提交失败后可以重新合并。
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    removeParts(uploadId, sources);
                }
            });
        } else {
            removeParts(uploadId, sources);
        }
        return objectKey;
    }

    @Override
    public InputStream getObject(String objectKey) {
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("读取 MinIO 对象失败", exception);
        }
    }

    @Override
    public long objectSize(String objectKey) {
        try {
            return client.statObject(StatObjectArgs.builder().bucket(bucket).object(objectKey).build()).size();
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("读取 MinIO 对象大小失败", exception);
        }
    }

    @Override
    public InputStream getObject(String objectKey, long offset, long length) {
        try {
            return client.getObject(GetObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .offset(offset)
                    .length(length)
                    .build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("按范围读取 MinIO 对象失败", exception);
        }
    }

    @Override
    public List<Integer> listParts(String uploadId) {
        String prefix = partPrefix(uploadId);
        List<Integer> parts = new ArrayList<>();
        try {
            for (Result<Item> result : client.listObjects(ListObjectsArgs.builder()
                    .bucket(bucket).prefix(prefix).build())) {
                String suffix = result.get().objectName().substring(prefix.length());
                if (PART_NUMBER.matcher(suffix).matches()) {
                    long partNo = Long.parseLong(suffix);
                    if (partNo <= Integer.MAX_VALUE) {
                        parts.add((int) partNo);
                    }
                }
            }
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("查询 MinIO 分片失败", exception);
        }
        parts.sort(Integer::compareTo);
        return parts;
    }

    @Override
    public long uploadedPartsSize(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return 0L;
        }
        String prefix = partPrefix(uploadId);
        long total = 0L;
        try {
            for (Result<Item> result : client.listObjects(ListObjectsArgs.builder()
                    .bucket(bucket).prefix(prefix).build())) {
                Item item = result.get();
                String suffix = item.objectName().substring(prefix.length());
                if (PART_NUMBER.matcher(suffix).matches()) {
                    long size = Math.max(0L, item.size());
                    total = total > Long.MAX_VALUE - size ? Long.MAX_VALUE : total + size;
                }
            }
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("查询 MinIO 分片大小失败", exception);
        }
        return total;
    }

    @Override
    public void deleteObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (MinioException | IOException | GeneralSecurityException | RuntimeException exception) {
            LOGGER.warn("删除 MinIO 对象 {} 失败", objectKey, exception);
        }
    }

    @Override
    public void deleteByPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return;
        }
        List<DeleteObject> objects = new ArrayList<>();
        try {
            for (Result<Item> result : client.listObjects(ListObjectsArgs.builder()
                    .bucket(bucket).prefix(prefix).recursive(true).build())) {
                objects.add(new DeleteObject(result.get().objectName()));
            }
        } catch (MinioException | IOException | GeneralSecurityException | RuntimeException exception) {
            LOGGER.warn("列出 MinIO 前缀 {} 下的对象失败", prefix, exception);
        }
        if (objects.isEmpty()) {
            return;
        }
        try {
            for (Result<DeleteError> result : client.removeObjects(RemoveObjectsArgs.builder()
                    .bucket(bucket).objects(objects).build())) {
                DeleteError error = result.get();
                LOGGER.warn("删除 MinIO 对象 {} 失败，错误码 {}", error.objectName(), error.code());
            }
        } catch (MinioException | IOException | GeneralSecurityException | RuntimeException exception) {
            LOGGER.warn("删除 MinIO 前缀 {} 下的对象失败", prefix, exception);
        }
    }

    @Override
    public void abortMultipart(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return;
        }
        deleteByPrefix(partPrefix(uploadId));
    }

    @Override
    public String internalPath(String objectKey) {
        if (objectKey == null || objectKey.isBlank() || bucket == null || bucket.isBlank()) {
            return null;
        }
        String normalizedBucket = normalizePathSegments(bucket, true);
        String normalizedKey = normalizePathSegments(objectKey, false);
        return "/" + normalizedBucket + "/" + normalizedKey;
    }

    @Override
    public String presignedGetUrl(String objectKey, Duration expiry) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        long seconds = expiry == null ? 300L : expiry.getSeconds();
        int boundedSeconds = (int) Math.max(1L, Math.min(seconds, 604800L));
        try {
            return client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(objectKey)
                    .expiry(boundedSeconds)
                    .build());
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("生成 MinIO 预签名地址失败", exception);
        }
    }

    @Override
    public Optional<String> presignPartUrl(String uploadId, int partNo, Duration expiry) {
        if (!presignEnabled || uploadId == null || uploadId.isBlank() || partNo <= 0) {
            return Optional.empty();
        }
        long seconds = expiry == null ? 300L : expiry.getSeconds();
        int boundedSeconds = (int) Math.max(1L, Math.min(seconds, 604800L));
        try {
            return Optional.of(presignClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.PUT)
                    .bucket(bucket)
                    .object(partKey(uploadId, partNo))
                    .expiry(boundedSeconds)
                    .build()));
        } catch (MinioException | IOException | GeneralSecurityException exception) {
            throw new IllegalStateException("生成 MinIO 分片预签名地址失败", exception);
        }
    }

    @Override
    public String internalPresignedPath(String objectKey, Duration expiry) {
        String path = internalPath(objectKey);
        if (path == null) {
            return null;
        }
        String presignedUrl = presignedGetUrl(objectKey, expiry);
        if (presignedUrl == null || presignedUrl.isBlank()) {
            return path;
        }
        String rawQuery = URI.create(presignedUrl).getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return path;
        }
        return path + "?" + rawQuery;
    }

    private static String normalizePathSegments(String value, boolean singleSegment) {
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch < 0x20 || ch == 0x7F || ch == '\\' || ch == '%' || ch == '?' || ch == '#') {
                throw new IllegalArgumentException("非法存储路径");
            }
        }
        List<String> segments = new ArrayList<>();
        for (String raw : value.split("/")) {
            if (raw.isEmpty()) {
                continue;
            }
            if (".".equals(raw) || "..".equals(raw)) {
                throw new IllegalArgumentException("非法存储路径");
            }
            segments.add(raw);
        }
        if (segments.isEmpty() || (singleSegment && segments.size() != 1)) {
            throw new IllegalArgumentException("非法存储路径");
        }
        return String.join("/", segments);
    }

    private void removeParts(String uploadId, List<ComposeSource> sources) {
        for (ComposeSource source : sources) {
            try {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(source.object()).build());
            } catch (MinioException | IOException | GeneralSecurityException | RuntimeException exception) {
                LOGGER.warn("清理上传会话 {} 的临时分片 {} 失败", uploadId, source.object(), exception);
            }
        }
    }

    private String partKey(String uploadId, int partNo) {
        return partPrefix(uploadId) + partNo;
    }

    private String partPrefix(String uploadId) {
        return "uploads/" + uploadId + "/part-";
    }
}
