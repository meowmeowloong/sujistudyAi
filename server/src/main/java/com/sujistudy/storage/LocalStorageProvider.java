package com.sujistudy.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Component
@Profile("desktop")
public class LocalStorageProvider implements StorageProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocalStorageProvider.class);
    private static final Pattern PART_FILE = Pattern.compile("^part-([1-9][0-9]{0,9})$");
    private static final int BUFFER_SIZE = 64 * 1024;

    private final Path storageRoot;
    private final Path objectsDir;
    private final Path multipartDir;
    private final Path refsDir;

    @Autowired
    public LocalStorageProvider(@Value("${SUJISTUDY_DESKTOP_DATA_DIR:}") String desktopDataDir) {
        this(resolveStorageRoot(desktopDataDir));
    }

    public LocalStorageProvider(Path storageRoot) {
        if (storageRoot == null) {
            throw new IllegalArgumentException("本地存储根目录不能为空");
        }
        this.storageRoot = storageRoot.toAbsolutePath().normalize();
        this.objectsDir = this.storageRoot.resolve("objects").normalize();
        this.multipartDir = this.storageRoot.resolve("multipart").normalize();
        this.refsDir = this.storageRoot.resolve("refs").normalize();
        try {
            Files.createDirectories(objectsDir);
            Files.createDirectories(multipartDir);
            Files.createDirectories(refsDir);
        } catch (IOException exception) {
            throw new IllegalStateException("初始化本地存储目录失败：" + this.storageRoot, exception);
        }
    }

    private static Path resolveStorageRoot(String desktopDataDir) {
        Path dataDir;
        if (desktopDataDir != null && !desktopDataDir.isBlank()) {
            dataDir = Paths.get(desktopDataDir.strip());
        } else {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                dataDir = Paths.get(localAppData, "SujiStudyAI");
            } else {
                dataDir = Paths.get(System.getProperty("user.home", "."), ".sujistudy");
            }
        }
        return dataDir.toAbsolutePath().normalize().resolve("storage");
    }

    public Path root() {
        return storageRoot;
    }

    @Override
    public String initMultipart(String objectKey) {
        if (objectKey != null && !objectKey.isBlank()) {
            validateObjectKey(objectKey);
        }
        String uploadId = UUID.randomUUID().toString();
        try {
            Files.createDirectories(resolveMultipartUploadDir(uploadId));
        } catch (IOException exception) {
            throw new IllegalStateException("创建本地分片上传会话失败", exception);
        }
        return uploadId;
    }

    @Override
    public void uploadPart(String uploadId, int partNo, InputStream in, long size, String contentType) {
        if (in == null) {
            throw new IllegalArgumentException("分片内容不能为空");
        }
        if (partNo <= 0) {
            throw new IllegalArgumentException("分片号必须大于 0");
        }
        Path uploadDir = resolveMultipartUploadDir(validateUploadId(uploadId));
        Path target = resolveSafe(uploadDir, "part-" + partNo);
        try {
            Files.createDirectories(uploadDir);
            writeAtomically(target, in, size);
        } catch (IOException exception) {
            throw new IllegalStateException("写入本地分片失败", exception);
        }
    }

    @Override
    public void putObject(String objectKey, InputStream in, long size, String contentType) {
        if (in == null) {
            throw new IllegalArgumentException("对象内容不能为空");
        }
        Path target = resolveSafe(objectsDir, validateObjectKey(objectKey));
        try {
            writeAtomically(target, in, size);
        } catch (IOException exception) {
            throw new IllegalStateException("写入本地对象失败", exception);
        }
        deleteRefQuietly(objectKey);
    }

    @Override
    public String complete(String uploadId, String objectKey, int totalParts) {
        String validUploadId = validateUploadId(uploadId);
        String validObjectKey = validateObjectKey(objectKey);
        if (totalParts <= 0) {
            throw new IllegalArgumentException("总分片数必须大于 0");
        }
        Path uploadDir = resolveMultipartUploadDir(validUploadId);
        Path target = resolveSafe(objectsDir, validObjectKey);
        List<Path> parts = new ArrayList<>(totalParts);
        StringJoiner missing = new StringJoiner(", ");
        for (int partNo = 1; partNo <= totalParts; partNo++) {
            Path part = resolveSafe(uploadDir, "part-" + partNo);
            if (!Files.isRegularFile(part)) {
                missing.add(Integer.toString(partNo));
            } else {
                parts.add(part);
            }
        }
        if (missing.length() > 0) {
            throw new IllegalStateException("缺少分片：" + missing);
        }

        Path temp = null;
        try {
            Files.createDirectories(target.getParent());
            temp = target.getParent().resolve("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
            try (FileChannel output = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                for (Path part : parts) {
                    try (InputStream input = Files.newInputStream(part)) {
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            writeFully(output, buffer, read);
                        }
                    }
                }
                output.force(true);
            }
            moveAtomically(temp, target);
            temp = null;
            deleteRefQuietly(validObjectKey);
        } catch (IOException exception) {
            throw new IllegalStateException("合并本地分片失败", exception);
        } finally {
            deleteQuietly(temp);
        }
        deleteTreeQuietly(uploadDir);
        return validObjectKey;
    }

    @Override
    public InputStream getObject(String objectKey) {
        Path path = resolveReadablePath(objectKey);
        try {
            return Files.newInputStream(path);
        } catch (IOException exception) {
            throw new IllegalStateException("读取本地对象失败", exception);
        }
    }

    @Override
    public long objectSize(String objectKey) {
        Path path = resolveReadablePath(objectKey);
        try {
            return Files.size(path);
        } catch (IOException exception) {
            throw new IllegalStateException("读取本地对象大小失败", exception);
        }
    }

    @Override
    public InputStream getObject(String objectKey, long offset, long length) {
        if (offset < 0) {
            throw new IllegalArgumentException("读取偏移不能为负数");
        }
        if (length <= 0) {
            throw new IllegalArgumentException("读取长度必须为正数");
        }
        Path path = resolveReadablePath(objectKey);
        FileChannel channel = null;
        try {
            channel = FileChannel.open(path, StandardOpenOption.READ);
            long size = channel.size();
            if (offset >= size) {
                channel.close();
                return new ByteArrayInputStream(new byte[0]);
            }
            long boundedLength = Math.min(length, size - offset);
            return new BoundedFileChannelInputStream(channel, offset, boundedLength);
        } catch (IOException exception) {
            closeQuietly(channel);
            throw new IllegalStateException("按范围读取本地对象失败", exception);
        }
    }

    @Override
    public List<Integer> listParts(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return List.of();
        }
        Path uploadDir = resolveMultipartUploadDir(validateUploadId(uploadId));
        if (!Files.isDirectory(uploadDir)) {
            return List.of();
        }
        List<Integer> parts = new ArrayList<>();
        try (Stream<Path> entries = Files.list(uploadDir)) {
            entries.filter(Files::isRegularFile).forEach(file -> {
                Matcher matcher = PART_FILE.matcher(file.getFileName().toString());
                if (matcher.matches()) {
                    long partNo = Long.parseLong(matcher.group(1));
                    if (partNo > 0 && partNo <= Integer.MAX_VALUE) {
                        parts.add((int) partNo);
                    }
                }
            });
        } catch (IOException exception) {
            throw new IllegalStateException("查询本地分片失败", exception);
        }
        parts.sort(Integer::compareTo);
        return parts;
    }

    @Override
    public long uploadedPartsSize(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return 0L;
        }
        Path uploadDir = resolveMultipartUploadDir(validateUploadId(uploadId));
        if (!Files.isDirectory(uploadDir)) {
            return 0L;
        }
        long total = 0L;
        try (Stream<Path> entries = Files.list(uploadDir)) {
            List<Path> files = entries.filter(Files::isRegularFile).toList();
            for (Path file : files) {
                if (!PART_FILE.matcher(file.getFileName().toString()).matches()) {
                    continue;
                }
                long size = Math.max(0L, Files.size(file));
                total = total > Long.MAX_VALUE - size ? Long.MAX_VALUE : total + size;
            }
        } catch (IOException exception) {
            throw new IllegalStateException("查询本地分片大小失败", exception);
        }
        return total;
    }

    @Override
    public void deleteObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        String validKey = validateObjectKey(objectKey);
        deleteQuietly(resolveSafe(objectsDir, validKey));
        deleteRefQuietly(validKey);
    }

    @Override
    public void deleteByPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return;
        }
        String validPrefix = validateRelativePath(prefix, true);
        deleteMatching(objectsDir, validPrefix);
        deleteMatching(refsDir, validPrefix);
        String[] segments = validPrefix.split("/");
        if (segments.length >= 2 && "uploads".equals(segments[0]) && !segments[1].isBlank()) {
            deleteTreeQuietly(resolveSafe(multipartDir, validateUploadId(segments[1])));
        }
    }

    @Override
    public void abortMultipart(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            return;
        }
        deleteTreeQuietly(resolveMultipartUploadDir(validateUploadId(uploadId)));
    }

    /**
     * 登记零拷贝本地源文件。仅在本应用的 refs 目录写入指针文件，读取时直接打开原文件。
     */
    public void registerLocalFile(String objectKey, Path sourceFile) {
        String validKey = validateObjectKey(objectKey);
        if (sourceFile == null) {
            throw new IllegalArgumentException("本地源文件不能为空");
        }
        Path source = sourceFile.toAbsolutePath().normalize();
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("本地源文件不存在");
        }
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("本地源文件必须是普通文件");
        }
        if (!Files.isReadable(source)) {
            throw new IllegalArgumentException("本地源文件不可读");
        }
        try {
            if (Files.size(source) <= 0) {
                throw new IllegalArgumentException("本地源文件为空");
            }
        } catch (IOException exception) {
            throw new IllegalStateException("读取本地源文件大小失败", exception);
        }

        Path ref = resolveSafe(refsDir, validKey);
        Path temp = null;
        try {
            Files.createDirectories(ref.getParent());
            temp = ref.getParent().resolve("." + ref.getFileName() + "." + UUID.randomUUID() + ".tmp");
            Files.writeString(temp, source.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            moveAtomically(temp, ref);
            temp = null;
        } catch (IOException exception) {
            throw new IllegalStateException("登记本地源文件引用失败", exception);
        } finally {
            deleteQuietly(temp);
        }
        deleteQuietly(resolveSafe(objectsDir, validKey));
    }

    private Path resolveReadablePath(String objectKey) {
        String validKey = validateObjectKey(objectKey);
        Path objectPath = resolveSafe(objectsDir, validKey);
        if (Files.isRegularFile(objectPath)) {
            return objectPath;
        }
        Path refPath = resolveSafe(refsDir, validKey);
        if (Files.isRegularFile(refPath)) {
            Path source = readRef(refPath);
            if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
                throw new IllegalStateException("本地源文件不可用：" + objectKey);
            }
            return source;
        }
        throw new IllegalStateException("本地对象不存在：" + objectKey);
    }

    private Path readRef(Path refPath) {
        String content;
        try {
            content = Files.readString(refPath, StandardCharsets.UTF_8).strip();
        } catch (IOException exception) {
            throw new IllegalStateException("读取本地源文件引用失败", exception);
        }
        if (content.isEmpty()) {
            throw new IllegalStateException("本地源文件引用为空");
        }
        Path source;
        try {
            source = Paths.get(content);
        } catch (InvalidPathException exception) {
            throw new IllegalStateException("本地源文件引用路径非法", exception);
        }
        if (!source.isAbsolute()) {
            throw new IllegalStateException("本地源文件引用必须是绝对路径");
        }
        return source.normalize();
    }

    private void deleteRefQuietly(String objectKey) {
        try {
            deleteQuietly(resolveSafe(refsDir, validateObjectKey(objectKey)));
        } catch (RuntimeException exception) {
            LOGGER.warn("删除本地源文件引用 {} 失败", objectKey, exception);
        }
    }

    private void deleteMatching(Path base, String prefix) {
        if (!Files.isDirectory(base)) {
            return;
        }
        String normalizedPrefix = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        List<Path> matches;
        try (Stream<Path> paths = Files.walk(base)) {
            matches = paths.filter(path -> !path.equals(base))
                    .filter(path -> {
                        String relative = base.relativize(path).toString().replace('\\', '/');
                        return relative.equals(normalizedPrefix) || relative.startsWith(prefix);
                    })
                    .sorted(Comparator.comparingInt((Path path) -> path.getNameCount()).reversed()
                            .thenComparing(Path::toString, Comparator.reverseOrder()))
                    .toList();
        } catch (IOException exception) {
            LOGGER.warn("列出本地存储前缀 {} 下的文件失败", prefix, exception);
            return;
        }
        for (Path path : matches) {
            if (Files.isDirectory(path)) {
                deleteEmptyDirectoryQuietly(path);
            } else {
                deleteQuietly(path);
            }
        }
    }

    private Path resolveMultipartUploadDir(String uploadId) {
        return resolveSafe(multipartDir, validateUploadId(uploadId));
    }

    private static Path resolveSafe(Path base, String relative) {
        Path resolved = base.resolve(relative).normalize();
        if (!resolved.startsWith(base)) {
            throw new IllegalArgumentException("非法存储路径");
        }
        return resolved;
    }

    private static String validateObjectKey(String objectKey) {
        return validateRelativePath(objectKey, false);
    }

    private static String validateRelativePath(String value, boolean allowTrailingSlash) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("非法存储路径");
        }
        if (value.startsWith("/")) {
            throw new IllegalArgumentException("非法存储路径");
        }
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch < 0x20 || ch == 0x7F || ch == '\\' || ch == ':' || ch == '*' || ch == '?'
                    || ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch == '%') {
                throw new IllegalArgumentException("非法存储路径");
            }
        }
        String work = value;
        if (work.endsWith("/")) {
            if (!allowTrailingSlash) {
                throw new IllegalArgumentException("非法存储路径");
            }
            work = work.substring(0, work.length() - 1);
        }
        if (work.isEmpty()) {
            throw new IllegalArgumentException("非法存储路径");
        }
        for (String segment : work.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)
                    || segment.endsWith(".") || segment.endsWith(" ")) {
                throw new IllegalArgumentException("非法存储路径");
            }
        }
        return value;
    }

    private static String validateUploadId(String uploadId) {
        if (uploadId == null || uploadId.isBlank()) {
            throw new IllegalArgumentException("非法上传编号");
        }
        if (".".equals(uploadId) || "..".equals(uploadId) || uploadId.endsWith(".") || uploadId.endsWith(" ")) {
            throw new IllegalArgumentException("非法上传编号");
        }
        for (int index = 0; index < uploadId.length(); index++) {
            char ch = uploadId.charAt(index);
            if (ch < 0x20 || ch == 0x7F || ch == '/' || ch == '\\' || ch == ':' || ch == '*'
                    || ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch == '%') {
                throw new IllegalArgumentException("非法上传编号");
            }
        }
        return uploadId;
    }

    private static void writeAtomically(Path target, InputStream input, long expectedSize) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = target.getParent().resolve("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            long written = 0L;
            try (FileChannel output = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (read == 0) {
                        continue;
                    }
                    writeFully(output, buffer, read);
                    written += read;
                }
                output.force(true);
            }
            if (expectedSize >= 0 && written != expectedSize) {
                throw new IOException("写入字节数与预期不一致，预期 " + expectedSize + "，实际 " + written);
            }
            moveAtomically(temp, target);
            temp = null;
        } finally {
            deleteQuietly(temp);
        }
    }

    private static void writeFully(FileChannel output, byte[] buffer, int length) throws IOException {
        ByteBuffer chunk = ByteBuffer.wrap(buffer, 0, length);
        while (chunk.hasRemaining()) {
            output.write(chunk);
        }
    }

    private static void moveAtomically(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTreeQuietly(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            List<Path> ordered = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path path : ordered) {
                deleteQuietly(path);
            }
        } catch (IOException exception) {
            LOGGER.warn("清理本地目录 {} 失败", directory, exception);
        }
    }

    private static void deleteEmptyDirectoryQuietly(Path directory) {
        try {
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // 目录仍包含未删除文件时保留。
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException exception) {
            LOGGER.warn("删除本地存储文件 {} 失败", path, exception);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException ignored) {
            // 关闭失败不覆盖原始异常。
        }
    }

    private static final class BoundedFileChannelInputStream extends InputStream {
        private final FileChannel channel;
        private long remaining;
        private long position;
        private boolean closed;

        private BoundedFileChannelInputStream(FileChannel channel, long position, long length) {
            this.channel = channel;
            this.position = position;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int read = read(single, 0, 1);
            return read < 0 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (buffer == null) {
                throw new NullPointerException();
            }
            if (offset < 0 || length < 0 || length > buffer.length - offset) {
                throw new IndexOutOfBoundsException();
            }
            if (length == 0) {
                return 0;
            }
            if (closed) {
                throw new IOException("流已关闭");
            }
            if (remaining <= 0) {
                return -1;
            }
            int toRead = (int) Math.min(length, remaining);
            int read = channel.read(ByteBuffer.wrap(buffer, offset, toRead), position);
            if (read < 0) {
                remaining = 0;
                return -1;
            }
            position += read;
            remaining -= read;
            return read;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            channel.close();
        }
    }
}
