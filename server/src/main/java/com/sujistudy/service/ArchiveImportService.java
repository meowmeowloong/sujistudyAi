package com.sujistudy.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.archive.ArchiveContentProcessor;
import com.sujistudy.archive.DroppedImage;
import com.sujistudy.archive.KeptImage;
import com.sujistudy.archive.ProcessedContent;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.extract.DocumentFormat;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import com.sujistudy.storage.StorageProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Service
public class ArchiveImportService {

    static final long MAX_ZIP_BYTES = 100 * 1024 * 1024L;
    static final int MAX_ZIP_ENTRIES = 1000;
    static final int MAX_ENTRY_BYTES = 20 * 1024 * 1024;
    static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 100 * 1024 * 1024L;

    private static final Pattern IMAGE_REF = Pattern.compile("!\\[[^\\]]*\\]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    private static final Charset GB18030 = Charset.forName("GB18030");

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final ArchiveContentProcessor archiveContentProcessor;

    public ArchiveImportService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                StorageProvider storageProvider, ArchiveContentProcessor archiveContentProcessor) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.archiveContentProcessor = archiveContentProcessor;
    }

    @Transactional
    public ArchiveImportResult importArchive(Long materialId) {
        if (materialId == null || materialId <= 0) {
            throw new IllegalArgumentException("材料 ID 必须大于 0");
        }
        Material material = materialMapper.selectById(materialId);
        if (material == null) {
            throw new MaterialNotFoundException("材料不存在，请先创建材料并完成上传");
        }
        String objectKey = material.getObjectKey();
        if (objectKey == null || objectKey.isBlank()) {
            throw new IllegalArgumentException("请先完成上传");
        }

        byte[] zipBytes;
        try (InputStream in = storageProvider.getObject(objectKey)) {
            zipBytes = readBounded(in, MAX_ZIP_BYTES, "压缩包体积超过上限（最大 100 MB）");
        } catch (IOException exception) {
            throw new IllegalStateException("读取压缩包失败", exception);
        }
        PreparedArchive prepared = prepareContent(materialId, zipBytes);
        String cleanedKey = "materials/" + materialId + "/content.md";
        uploadAssetsAndMarkdown(prepared, cleanedKey);
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getObjectKey, cleanedKey)
                .set(Material::getStatus, MaterialPreprocessService.STATUS_READY));
        saveImageBlocks(materialId, prepared.processed().keptImages());
        return new ArchiveImportResult(materialId, cleanedKey, prepared.processed().keptImages().size(),
                prepared.droppedImages());
    }

    @Transactional
    public boolean prepareUploadedArchive(Material material) {
        if (material == null || material.getId() == null || material.getId() <= 0) {
            return false;
        }
        String sourceKey = material.getObjectKey();
        if (sourceKey == null || sourceKey.isBlank() || sourceKey.endsWith("/content.md")) {
            return false;
        }
        byte[] zipBytes = readNonOfficeZipBytes(sourceKey);
        if (zipBytes == null) {
            return false;
        }

        Long materialId = material.getId();
        PreparedArchive prepared = prepareContent(materialId, zipBytes);
        String cleanedKey = sourceKey + "/content.md";
        int updated = materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .eq(Material::getObjectKey, sourceKey)
                .set(Material::getObjectKey, cleanedKey));
        if (updated != 1) {
            return false;
        }
        uploadAssetsAndMarkdown(prepared, cleanedKey);
        saveImageBlocks(materialId, prepared.processed().keptImages());
        material.setObjectKey(cleanedKey);
        return true;
    }

    private byte[] readNonOfficeZipBytes(String objectKey) {
        try (InputStream in = storageProvider.getObject(objectKey)) {
            if (in == null) {
                return null;
            }
            byte[] head = in.readNBytes(4);
            if (!DocumentFormat.isZip(head)) {
                return null;
            }
            byte[] tail = readBounded(in, MAX_ZIP_BYTES - head.length, "压缩包体积超过上限（最大 100 MB）");
            byte[] zipBytes = new byte[head.length + tail.length];
            System.arraycopy(head, 0, zipBytes, 0, head.length);
            System.arraycopy(tail, 0, zipBytes, head.length, tail.length);
            if (DocumentFormat.supports(zipBytes)) {
                return null;
            }
            return zipBytes;
        } catch (IOException exception) {
            throw new IllegalStateException("读取压缩包失败", exception);
        }
    }

    private PreparedArchive prepareContent(Long materialId, byte[] zipBytes) {
        Map<String, byte[]> entries = unzip(zipBytes);
        byte[] markdownBytes = entries.entrySet().stream()
                .filter(entry -> entry.getKey().toLowerCase(Locale.ROOT).endsWith(".md"))
                .map(Map.Entry::getValue)
                .max(Comparator.comparingInt(bytes -> bytes.length))
                .orElseThrow(() -> new IllegalArgumentException("压缩包内未找到 Markdown 文件"));
        String markdown = new String(markdownBytes, StandardCharsets.UTF_8);
        List<Map.Entry<String, byte[]>> assets = entries.entrySet().stream()
                .filter(entry -> !DEFAULT_CONTENT_TYPE.equals(contentTypeFor(entry.getKey())))
                .toList();
        Map<String, byte[]> referencedAssets = new LinkedHashMap<>();
        Set<String> usedAssets = new HashSet<>();
        Set<String> seenRefs = new HashSet<>();
        Matcher matcher = IMAGE_REF.matcher(markdown);
        while (matcher.find()) {
            String ref = matcher.group(1);
            if (ref.startsWith("http://") || ref.startsWith("https://") || !seenRefs.add(ref)) {
                continue;
            }
            String normalizedRef = ref.replace('\\', '/');
            assets.stream()
                    .filter(entry -> entry.getKey().equals(normalizedRef)
                            || entry.getKey().endsWith("/" + normalizedRef)
                            || basename(entry.getKey()).equals(basename(normalizedRef)))
                    .findFirst()
                    .ifPresent(entry -> {
                        referencedAssets.put(ref, entry.getValue());
                        usedAssets.add(entry.getKey());
                    });
        }

        ProcessedContent processed = archiveContentProcessor.process(materialId, markdown, referencedAssets);
        List<DroppedImage> dropped = new ArrayList<>(processed.droppedImages());
        for (Map.Entry<String, byte[]> asset : assets) {
            String name = asset.getKey();
            if (!usedAssets.contains(name)) {
                dropped.add(new DroppedImage(name, basename(name), "unreferenced"));
            }
        }
        return new PreparedArchive(processed, referencedAssets, dropped);
    }

    private void uploadAssetsAndMarkdown(PreparedArchive prepared, String cleanedKey) {
        for (KeptImage image : prepared.processed().keptImages()) {
            byte[] bytes = prepared.referencedAssets().get(image.originalRef());
            storageProvider.putObject(image.objectKey(), new ByteArrayInputStream(bytes),
                    bytes.length, contentTypeFor(image.filename()));
        }
        byte[] cleaned = prepared.processed().rewrittenMarkdown().getBytes(StandardCharsets.UTF_8);
        storageProvider.putObject(cleanedKey, new ByteArrayInputStream(cleaned), cleaned.length, "text/markdown");
    }

    private void saveImageBlocks(Long materialId, List<KeptImage> keptImages) {
        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, "IMAGE"));
        ObjectMapper objectMapper = new ObjectMapper();
        int index = 0;
        for (KeptImage image : keptImages) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("originalRef", image.originalRef());
            metadata.put("objectKey", image.objectKey());
            metadata.put("filename", image.filename());
            metadata.put("width", image.width());
            metadata.put("height", image.height());
            metadata.put("sizeBytes", image.sizeBytes());

            MaterialBlock block = new MaterialBlock();
            block.setMaterialId(materialId);
            block.setBlockType("IMAGE");
            block.setBlockIndex(index++);
            try {
                block.setText(objectMapper.writeValueAsString(metadata));
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("图片元数据序列化失败", exception);
            }
            materialBlockMapper.insert(block);
        }
    }

    private static Map<String, byte[]> unzip(byte[] zipBytes) {
        try {
            return unzip(zipBytes, StandardCharsets.UTF_8);
        } catch (ArchiveValidationException exception) {
            throw exception;
        } catch (IllegalArgumentException | IOException exception) {
            try {
                return unzip(zipBytes, GB18030);
            } catch (ArchiveValidationException fallbackValidation) {
                throw fallbackValidation;
            } catch (IllegalArgumentException | IOException fallbackException) {
                throw new IllegalStateException("读取压缩包失败", fallbackException);
            }
        }
    }

    private static Map<String, byte[]> unzip(byte[] zipBytes, Charset charset) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        int entryCount = 0;
        long totalUncompressed = 0L;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipBytes), charset)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new ArchiveValidationException("压缩包条目数超过上限（最多 " + MAX_ZIP_ENTRIES + " 项）");
                }
                String name = sanitizeEntryPath(entry.getName());
                if (entry.isDirectory() || name.endsWith("/")) {
                    continue;
                }
                if (!isSupportedArchiveEntry(name)) {
                    continue;
                }
                long declaredSize = entry.getSize();
                if (declaredSize > MAX_ENTRY_BYTES) {
                    throw new ArchiveValidationException("压缩包内单文件体积超过上限（最大 20 MB）");
                }
                if (declaredSize >= 0 && totalUncompressed + declaredSize > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                    throw new ArchiveValidationException("压缩包解压总体积超过上限（最大 100 MB）");
                }
                long entryLimit = Math.min(MAX_ENTRY_BYTES, MAX_TOTAL_UNCOMPRESSED_BYTES - totalUncompressed);
                byte[] content = readBounded(zip, entryLimit,
                        entryLimit < MAX_ENTRY_BYTES
                                ? "压缩包解压总体积超过上限（最大 100 MB）"
                                : "压缩包内单文件体积超过上限（最大 20 MB）");
                totalUncompressed += content.length;
                entries.put(name, content);
            }
        }
        return entries;
    }

    private static boolean isSupportedArchiveEntry(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".md")
                || !DEFAULT_CONTENT_TYPE.equals(contentTypeFor(name));
    }

    private static String sanitizeEntryPath(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new ArchiveValidationException("压缩包包含非法空路径");
        }
        String normalized = rawName.replace('\\', '/');
        if (normalized.startsWith("/")
                || (normalized.length() >= 2 && Character.isLetter(normalized.charAt(0)) && normalized.charAt(1) == ':')) {
            throw new ArchiveValidationException("压缩包包含非法路径：" + rawName);
        }
        for (String segment : normalized.split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw new ArchiveValidationException("压缩包包含非法路径：" + rawName);
            }
        }
        return normalized;
    }

    private static byte[] readBounded(InputStream in, long maxBytes, String tooLargeMessage) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new ArchiveValidationException(tooLargeMessage);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static final class ArchiveValidationException extends IllegalArgumentException {
        ArchiveValidationException(String message) {
            super(message);
        }
    }

    private static String contentTypeFor(String filename) {
        int dot = filename.lastIndexOf('.');
        String extension = dot < 0 ? "" : filename.substring(dot).toLowerCase(Locale.ROOT);
        return switch (extension) {
            case ".png" -> "image/png";
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".gif" -> "image/gif";
            case ".webp" -> "image/webp";
            default -> DEFAULT_CONTENT_TYPE;
        };
    }

    private static String basename(String name) {
        return name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
    }

    private record PreparedArchive(ProcessedContent processed, Map<String, byte[]> referencedAssets,
                                   List<DroppedImage> droppedImages) {
    }

    public record ArchiveImportResult(Long materialId, String mdObjectKey, int keptImages,
                                      List<DroppedImage> droppedImages) {
    }
}
