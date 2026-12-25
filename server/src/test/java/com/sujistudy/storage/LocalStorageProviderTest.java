package com.sujistudy.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalStorageProviderTest {

    @TempDir
    Path tempDir;

    private LocalStorageProvider provider() {
        return new LocalStorageProvider(tempDir.resolve("storage"));
    }

    @Test
    void uploadsPartsAtomicallyCompletesInOrderAndCleansParts() throws Exception {
        LocalStorageProvider provider = provider();
        String uploadId = provider.initMultipart("materials/1/object.bin");
        byte[] first = "hello ".getBytes(StandardCharsets.UTF_8);
        byte[] second = "world".getBytes(StandardCharsets.UTF_8);

        provider.uploadPart(uploadId, 1, new ByteArrayInputStream(first), first.length, "application/octet-stream");
        provider.uploadPart(uploadId, 2, new ByteArrayInputStream(second), second.length, "application/octet-stream");

        assertThat(provider.listParts(uploadId)).containsExactly(1, 2);
        assertThat(provider.uploadedPartsSize(uploadId)).isEqualTo(first.length + second.length);

        String completed = provider.complete(uploadId, "materials/1/object.bin", 2);
        assertThat(completed).isEqualTo("materials/1/object.bin");
        assertThat(provider.objectSize(completed)).isEqualTo(first.length + second.length);
        try (InputStream in = provider.getObject(completed)) {
            assertThat(in.readAllBytes()).isEqualTo("hello world".getBytes(StandardCharsets.UTF_8));
        }
        assertThat(provider.listParts(uploadId)).isEmpty();
        assertThat(provider.uploadedPartsSize(uploadId)).isZero();
        assertThat(provider.root().resolve("multipart").resolve(uploadId)).doesNotExist();
    }

    @Test
    void detectsMissingPartsBeforePublishingObject() {
        LocalStorageProvider provider = provider();
        String uploadId = provider.initMultipart(null);
        byte[] payload = new byte[]{1, 2, 3};
        provider.uploadPart(uploadId, 1, new ByteArrayInputStream(payload), payload.length, null);
        provider.uploadPart(uploadId, 3, new ByteArrayInputStream(payload), payload.length, null);

        assertThatThrownBy(() -> provider.complete(uploadId, "materials/1/missing.bin", 3))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2");
        assertThat(provider.listParts(uploadId)).containsExactly(1, 3);
        assertThatThrownBy(() -> provider.objectSize("materials/1/missing.bin"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void streamsBoundedRangeBytesAndReleasesFileChannel() throws Exception {
        LocalStorageProvider provider = provider();
        byte[] payload = "0123456789abcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.UTF_8);
        provider.putObject("materials/2/range.txt", new ByteArrayInputStream(payload), payload.length, "text/plain");

        try (InputStream ranged = provider.getObject("materials/2/range.txt", 10L, 5L)) {
            assertThat(ranged.readAllBytes()).isEqualTo("abcde".getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream tail = provider.getObject("materials/2/range.txt", 30L, 100L)) {
            assertThat(tail.readAllBytes()).isEqualTo("uvwxyz".getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream beyond = provider.getObject("materials/2/range.txt", 100L, 5L)) {
            assertThat(beyond.readAllBytes()).isEmpty();
        }
        assertThatThrownBy(() -> provider.getObject("materials/2/range.txt", -1L, 5L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.getObject("materials/2/range.txt", 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class);

        provider.deleteObject("materials/2/range.txt");
        assertThat(provider.root().resolve("objects/materials/2/range.txt")).doesNotExist();
    }

    @Test
    void rejectsPathTraversalAndUnsafeNames() {
        LocalStorageProvider provider = provider();
        byte[] payload = new byte[]{1};
        for (String unsafe : new String[]{"../secret", "materials/../../secret", "/absolute",
                "materials\\..\\secret", "C:/Windows/secret", "materials//empty", "materials/1/%2e%2e"}) {
            assertThatThrownBy(() -> provider.putObject(unsafe,
                    new ByteArrayInputStream(payload), payload.length, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> provider.getObject(unsafe))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String unsafeId : new String[]{"../evil", "a/b", "a\\b", "C:", ".."}) {
            assertThatThrownBy(() -> provider.uploadPart(unsafeId, 1,
                    new ByteArrayInputStream(payload), payload.length, null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> provider.listParts(unsafeId))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> provider.abortMultipart(unsafeId))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(provider.listParts(" ")).isEmpty();
        provider.abortMultipart(" ");
        assertThatThrownBy(() -> provider.initMultipart("../evil")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.deleteByPrefix("../evil")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.getObject("materials/..")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void registersZeroCopyLocalVideoAndDeletingReferenceNeverDeletesOriginal() throws Exception {
        LocalStorageProvider provider = provider();
        byte[] video = "local-video-content-0123456789".getBytes(StandardCharsets.UTF_8);
        Path source = tempDir.resolve("原始视频.mp4");
        Files.write(source, video);
        String key = "local-video-key";

        provider.registerLocalFile(key, source);

        Path refPointer = provider.root().resolve("refs").resolve("local-video-key");
        assertThat(refPointer).exists();
        assertThat(provider.root().resolve("objects").resolve("local-video-key")).doesNotExist();
        assertThat(provider.objectSize(key)).isEqualTo(video.length);
        try (InputStream all = provider.getObject(key)) {
            assertThat(all.readAllBytes()).isEqualTo(video);
        }
        try (InputStream range = provider.getObject(key, 6L, 5L)) {
            assertThat(range.readAllBytes()).isEqualTo("video".getBytes(StandardCharsets.UTF_8));
        }

        provider.deleteObject(key);
        assertThat(refPointer).doesNotExist();
        assertThat(source).exists().hasBinaryContent(video);
        assertThatThrownBy(() -> provider.getObject(key)).isInstanceOf(IllegalStateException.class);

        provider.registerLocalFile(key, source);
        provider.deleteByPrefix("local-video-key");
        assertThat(source).exists().hasBinaryContent(video);
        assertThat(refPointer).doesNotExist();
    }

    @Test
    void deleteByPrefixAndAbortMultipartCleanOnlyOwnedStorage() {
        LocalStorageProvider provider = provider();
        byte[] payload = "abc".getBytes(StandardCharsets.UTF_8);
        provider.putObject("materials/2/a.txt", new ByteArrayInputStream(payload), payload.length, null);
        provider.putObject("materials/2/b.txt", new ByteArrayInputStream(payload), payload.length, null);
        provider.putObject("materials/3/c.txt", new ByteArrayInputStream(payload), payload.length, null);

        provider.deleteByPrefix("materials/2/");
        assertThatThrownBy(() -> provider.getObject("materials/2/a.txt")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.getObject("materials/2/b.txt")).isInstanceOf(IllegalStateException.class);
        assertThat(provider.objectSize("materials/3/c.txt")).isEqualTo(3L);
        assertThat(provider.root().resolve("objects/materials/2")).doesNotExist();

        String uploadId = provider.initMultipart(null);
        provider.uploadPart(uploadId, 1, new ByteArrayInputStream(payload), payload.length, null);
        assertThat(provider.listParts(uploadId)).containsExactly(1);
        provider.abortMultipart(uploadId);
        assertThat(provider.listParts(uploadId)).isEmpty();
        assertThat(provider.root().resolve("multipart").resolve(uploadId)).doesNotExist();
    }
}
