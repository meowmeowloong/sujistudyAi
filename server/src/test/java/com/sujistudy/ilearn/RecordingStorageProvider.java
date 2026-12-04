package com.sujistudy.ilearn;

import com.sujistudy.storage.StorageProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 记录分片上传全过程的内存存储，用于验证 Range 并发下载的合并顺序、分片号与清理动作。
 */
class RecordingStorageProvider implements StorageProvider {

    static final String UPLOAD_ID = "upload-1";

    final Map<Integer, byte[]> parts = new ConcurrentHashMap<>();
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> abortedUploadIds = new CopyOnWriteArrayList<>();
    final List<String> deletedObjectKeys = new CopyOnWriteArrayList<>();
    final List<Integer> completedTotalParts = new CopyOnWriteArrayList<>();

    @Override
    public String initMultipart(String objectKey) {
        calls.add("initMultipart:" + objectKey);
        return UPLOAD_ID;
    }

    @Override
    public void uploadPart(String uploadId, int partNo, InputStream in, long size, String contentType) {
        byte[] data = readAll(in);
        if (data.length != size) {
            throw new IllegalStateException("分片 " + partNo + " 声明 " + size + " 字节，实际 " + data.length);
        }
        parts.put(partNo, data);
        calls.add("uploadPart:" + partNo);
    }

    @Override
    public void putObject(String objectKey, InputStream in, long size, String contentType) {
        byte[] data = readAll(in);
        if (data.length != size) {
            throw new IllegalStateException("对象声明 " + size + " 字节，实际 " + data.length);
        }
        objects.put(objectKey, data);
        calls.add("putObject:" + objectKey);
    }

    @Override
    public String complete(String uploadId, String objectKey, int totalParts) {
        completedTotalParts.add(totalParts);
        objects.put(objectKey, assemble(totalParts));
        calls.add("complete:" + totalParts);
        return objectKey;
    }

    @Override
    public InputStream getObject(String objectKey) {
        return new java.io.ByteArrayInputStream(objects.getOrDefault(objectKey, new byte[0]));
    }

    @Override
    public long objectSize(String objectKey) {
        return objects.getOrDefault(objectKey, new byte[0]).length;
    }

    @Override
    public InputStream getObject(String objectKey, long offset, long length) {
        byte[] data = objects.getOrDefault(objectKey, new byte[0]);
        int from = (int) Math.min(offset, data.length);
        int to = (int) Math.min(offset + length, data.length);
        return new java.io.ByteArrayInputStream(java.util.Arrays.copyOfRange(data, from, to));
    }

    @Override
    public List<Integer> listParts(String uploadId) {
        List<Integer> numbers = new ArrayList<>(parts.keySet());
        numbers.sort(Integer::compareTo);
        return numbers;
    }

    @Override
    public void deleteObject(String objectKey) {
        deletedObjectKeys.add(objectKey);
        calls.add("deleteObject:" + objectKey);
        objects.remove(objectKey);
    }

    @Override
    public void abortMultipart(String uploadId) {
        abortedUploadIds.add(uploadId);
        calls.add("abortMultipart:" + uploadId);
        parts.clear();
    }

    int countCalls(String prefix) {
        return (int) calls.stream().filter(call -> call.startsWith(prefix)).count();
    }

    /** 指定前缀最后一次出现的下标，用于断言动作先后顺序。 */
    int lastCallIndex(String prefix) {
        for (int index = calls.size() - 1; index >= 0; index--) {
            if (calls.get(index).startsWith(prefix)) {
                return index;
            }
        }
        return -1;
    }

    /** 按分片号升序拼接，缺片即视为合并失败，与 MinIO 的行为一致。 */
    private byte[] assemble(int totalParts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int partNo = 1; partNo <= totalParts; partNo++) {
            byte[] data = parts.get(partNo);
            if (data == null) {
                throw new IllegalStateException("缺少分片 " + partNo + "，无法合并");
            }
            out.write(data, 0, data.length);
        }
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream in) {
        try (InputStream source = in) {
            return source.readAllBytes();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
