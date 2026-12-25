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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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

    private static final Logger LOGGER = LoggerFactory.getLogger(ArchiveImportService.class);

    static final long MAX_ZIP_BYTES = 100 * 1024 * 1024L;
    static final int MAX_ZIP_ENTRIES = 1000;
    static final int MAX_ENTRY_BYTES = 20 * 1024 * 1024;
    static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 100 * 1024 * 1024L;
    static final int MAX_TITLE_LENGTH = 200;
    static final int MAX_SPLIT_MATERIALS = 200;

    private static final Pattern IMAGE_REF = Pattern.compile("!\\[[^\\]]*\\]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";
    private static final Charset GB18030 = Charset.forName("GB18030");

    private final MaterialMapper materialMapper;
    private final MaterialBlockMapper materialBlockMapper;
    private final StorageProvider storageProvider;
    private final ArchiveContentProcessor archiveContentProcessor;
    private final MaterialService materialService;
    private TaskQueueGateway taskQueueGateway;

    public ArchiveImportService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                StorageProvider storageProvider, ArchiveContentProcessor archiveContentProcessor,
                                MaterialService materialService) {
        this(materialMapper, materialBlockMapper, storageProvider, archiveContentProcessor, materialService, null);
    }

    @Autowired
    public ArchiveImportService(MaterialMapper materialMapper, MaterialBlockMapper materialBlockMapper,
                                StorageProvider storageProvider, ArchiveContentProcessor archiveContentProcessor,
                                MaterialService materialService, @Nullable PreprocessProducer preprocessProducer) {
        this.materialMapper = materialMapper;
        this.materialBlockMapper = materialBlockMapper;
        this.storageProvider = storageProvider;
        this.archiveContentProcessor = archiveContentProcessor;
        this.materialService = materialService;
        this.taskQueueGateway = preprocessProducer == null ? null : TaskQueueGateway.preprocessOnly(preprocessProducer);
    }

    @Autowired(required = false)
    public void setTaskQueueGateway(TaskQueueGateway taskQueueGateway) {
        if (taskQueueGateway != null) {
            this.taskQueueGateway = taskQueueGateway;
        }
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
        Map<String, byte[]> entries = unzip(zipBytes);
        List<String> markdowns = markdownEntries(entries);
        if (markdowns.size() > 1) {
            List<Long> splitIds = splitIntoMaterials(material, entries, markdowns);
            // 容器材料已删除，materialId 置空，结果以拆出的材料列表为准。
            return new ArchiveImportResult(null, null, 0, List.of(), true, splitIds);
        }

        PreparedArchive prepared = prepareContent(materialId, entries, markdowns.get(0));
        String cleanedKey = "materials/" + materialId + "/content.md";
        uploadAssetsAndMarkdown(prepared, cleanedKey);
        deleteArchiveAfterCommit(objectKey);
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .set(Material::getObjectKey, cleanedKey)
                .set(Material::getStatus, MaterialPreprocessService.STATUS_READY));
        saveImageBlocks(materialId, prepared.processed().keptImages(), prepared.processed().rewrittenMarkdown());
        return new ArchiveImportResult(materialId, cleanedKey, prepared.processed().keptImages().size(),
                prepared.droppedImages());
    }

    @Transactional
    public ArchivePrepareResult prepareUploadedArchive(Material material) {
        if (material == null || material.getId() == null || material.getId() <= 0) {
            return ArchivePrepareResult.notHandled();
        }
        Long materialId = material.getId();
        String sourceKey = material.getObjectKey();
        if (sourceKey == null || sourceKey.isBlank() || sourceKey.endsWith("/content.md")) {
            return ArchivePrepareResult.notHandled();
        }
        // 容器材料拆分后已删除，重复调用按未处理返回，不抛异常。
        if (materialMapper.selectById(materialId) == null) {
            return ArchivePrepareResult.notHandled();
        }
        byte[] zipBytes = readNonOfficeZipBytes(sourceKey);
        if (zipBytes == null) {
            return ArchivePrepareResult.notHandled();
        }

        Map<String, byte[]> entries = unzip(zipBytes);
        List<String> markdowns = markdownEntries(entries);
        if (markdowns.size() > 1) {
            return ArchivePrepareResult.split(splitIntoMaterials(material, entries, markdowns));
        }

        PreparedArchive prepared = prepareContent(materialId, entries, markdowns.get(0));
        String cleanedKey = "materials/" + materialId + "/content.md";
        String updatedTitle = titleFor(markdowns.get(0));
        int updated = materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, materialId)
                .eq(Material::getObjectKey, sourceKey)
                .set(Material::getObjectKey, cleanedKey)
                .set(Material::getTitle, updatedTitle));
        if (updated != 1) {
            return ArchivePrepareResult.notHandled();
        }
        uploadAssetsAndMarkdown(prepared, cleanedKey);
        saveImageBlocks(materialId, prepared.processed().keptImages(), prepared.processed().rewrittenMarkdown());
        deleteArchiveAfterCommit(sourceKey);
        material.setObjectKey(cleanedKey);
        material.setTitle(updatedTitle);
        return ArchivePrepareResult.handled(materialId);
    }

    // 多 Markdown 压缩包按条目拆成独立材料，各自保存正文与引用图片，最后删除容器材料。
    private List<Long> splitIntoMaterials(Material parent, Map<String, byte[]> entries, List<String> markdowns) {
        if (markdowns.size() > MAX_SPLIT_MATERIALS) {
            throw new IllegalArgumentException("压缩包内 Markdown 文件超过上限（最多 " + MAX_SPLIT_MATERIALS + " 个）");
        }
        String materialType = parent.getMaterialType() == null ? null : parent.getMaterialType().name();
        if (materialType == null) {
            throw new IllegalArgumentException("压缩包材料缺少类型，无法拆分");
        }
        List<Long> createdIds = new ArrayList<>(markdowns.size());
        for (String entryName : markdowns) {
            Material created = materialService.create(materialType, titleFor(entryName), parent.getUserId());
            Long createdId = created.getId();
            PreparedArchive prepared = prepareContent(createdId, entries, entryName);
            String cleanedKey = "materials/" + createdId + "/content.md";
            uploadAssetsAndMarkdown(prepared, cleanedKey);
            saveImageBlocks(createdId, prepared.processed().keptImages(), prepared.processed().rewrittenMarkdown());
            materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                    .eq(Material::getId, createdId)
                    .set(Material::getObjectKey, cleanedKey)
                    .set(Material::getStatus, MaterialPreprocessService.STATUS_READY));
            createdIds.add(createdId);
        }
        removeParentArchive(parent);
        publishPreprocess(createdIds);
        return createdIds;
    }

    // 拆出的材料已经带正文，入库后交回正常预处理流程做文本抽取、题目抽取与向量索引。
    private void publishPreprocess(List<Long> materialIds) {
        if (taskQueueGateway == null || materialIds.isEmpty()) {
            return;
        }
        Runnable publish = () -> {
            for (Long materialId : materialIds) {
                try {
                    taskQueueGateway.enqueuePreprocess(materialId);
                } catch (RuntimeException exception) {
                    LOGGER.warn("拆分后的材料 {} 预处理入队失败", materialId, exception);
                }
            }
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            publish.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publish.run();
            }
        });
    }

    private void deleteArchiveAfterCommit(String sourceKey) {
        Runnable cleanup = () -> deleteObjectQuietly(sourceKey);
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cleanup.run();
                }
            });
        } else {
            cleanup.run();
        }
    }

    private void removeParentArchive(Material parent) {
        Long parentId = parent.getId();
        Long userId = parent.getUserId();
        if (userId != null) {
            // 归属用户存在时复用材料删除：块、题目、上传会话与外部对象统一清理。
            materialService.delete(parentId, userId);
            return;
        }
        // 历史材料没有归属用户，删除入口的归属校验会拒绝，只清理块、行与对象。
        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, parentId));
        if (materialMapper.delete(Wrappers.<Material>lambdaQuery()
                .eq(Material::getId, parentId)
                .eq(Material::getObjectKey, parent.getObjectKey())) != 1) {
            throw new IllegalStateException("压缩包材料已被其他任务拆分，本次拆分已回滚");
        }
        cleanupArchiveObjects(parentId, parent.getObjectKey());
    }

    private void cleanupArchiveObjects(Long parentId, String sourceKey) {
        Runnable cleanup = () -> {
            deleteObjectQuietly(sourceKey);
            deletePrefixQuietly("materials/" + parentId + "/");
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            cleanup.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cleanup.run();
            }
        });
    }

    private void deleteObjectQuietly(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            storageProvider.deleteObject(objectKey);
        } catch (RuntimeException exception) {
            LOGGER.warn("清理压缩包对象 {} 失败", objectKey, exception);
        }
    }

    private void deletePrefixQuietly(String prefix) {
        try {
            storageProvider.deleteByPrefix(prefix);
        } catch (RuntimeException exception) {
            LOGGER.warn("清理压缩包前缀 {} 失败", prefix, exception);
        }
    }

    private static List<String> markdownEntries(Map<String, byte[]> entries) {
        List<String> markdowns = entries.keySet().stream()
                .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".md"))
                .sorted()
                .toList();
        if (markdowns.isEmpty()) {
            throw new IllegalArgumentException("压缩包内未找到 Markdown 文件");
        }
        return markdowns;
    }

    // 标题保留 .md 后缀：前端靠后缀判断材料能否走 Markdown 预览，去掉后缀会让预览入口消失。
    private static String titleFor(String entryName) {
        String filename = basename(entryName);
        int dot = filename.lastIndexOf('.');
        String stem = (dot <= 0 ? filename : filename.substring(0, dot)).strip();
        // 本方法只处理 Markdown 条目，文件名没有扩展名时按 .md 补上。
        String extension = (dot <= 0 ? ".md" : filename.substring(dot)).strip();
        if (stem.isEmpty() || stem.startsWith(".")) {
            stem = "未命名 Markdown";
        }
        if (stem.codePointCount(0, stem.length()) + extension.length() > MAX_TITLE_LENGTH) {
            // 截断文件名主干，保留后缀完整。
            int keep = Math.max(1, MAX_TITLE_LENGTH - extension.length());
            stem = stem.substring(0, stem.offsetByCodePoints(0, Math.min(keep, stem.codePointCount(0, stem.length()))));
        }
        return stem + extension;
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

    private PreparedArchive prepareContent(Long materialId, Map<String, byte[]> entries, String markdownEntryName) {
        byte[] markdownBytes = entries.get(markdownEntryName);
        if (markdownBytes == null) {
            throw new IllegalArgumentException("压缩包内未找到 Markdown 文件");
        }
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

    private void saveImageBlocks(Long materialId, List<KeptImage> keptImages, String rewrittenMarkdown) {
        materialBlockMapper.delete(Wrappers.<MaterialBlock>lambdaQuery()
                .eq(MaterialBlock::getMaterialId, materialId)
                .eq(MaterialBlock::getBlockType, "IMAGE"));
        Map<String, ImageAnchor> anchors = locateImageAnchors(rewrittenMarkdown);
        ObjectMapper objectMapper = new ObjectMapper();
        int index = 0;
        for (KeptImage image : keptImages) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("originalRef", image.originalRef());
            metadata.put("aliases", image.aliases());
            metadata.put("objectKey", image.objectKey());
            metadata.put("filename", image.filename());
            metadata.put("width", image.width());
            metadata.put("height", image.height());
            metadata.put("sizeBytes", image.sizeBytes());
            ImageAnchor anchor = anchors.get(image.objectKey());
            if (anchor != null) {
                metadata.put("lineNo", anchor.lineNo());
                if (anchor.section() != null && !anchor.section().isBlank()) {
                    metadata.put("section", anchor.section());
                }
                if (anchor.anchorText() != null && !anchor.anchorText().isBlank()) {
                    metadata.put("anchorText", anchor.anchorText());
                }
            }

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

    public static Map<String, ImageAnchor> locateImageAnchors(String markdown) {
        Map<String, ImageAnchor> anchors = new LinkedHashMap<>();
        if (markdown == null || markdown.isBlank()) {
            return anchors;
        }
        String[] lines = markdown.split("\\R");
        String currentSection = null;
        String lastAnchorText = null;
        Pattern headingPattern = Pattern.compile("^#{1,6}\\s+(.+?)(?:\\s+#+)?$");
        for (int i = 0; i < lines.length; i++) {
            String raw = lines[i];
            String trimmed = raw.strip();
            Matcher heading = headingPattern.matcher(trimmed);
            if (heading.matches()) {
                currentSection = heading.group(1).replaceAll("\\*+", "").strip();
                lastAnchorText = currentSection;
                continue;
            }
            Matcher img = IMAGE_REF.matcher(raw);
            while (img.find()) {
                String ref = img.group(1);
                if (!anchors.containsKey(ref)) {
                    anchors.put(ref, new ImageAnchor(i + 1, currentSection, lastAnchorText));
                }
            }
            String textOnly = IMAGE_REF.matcher(trimmed).replaceAll("").replaceAll("[*`]+", "").strip();
            if (!textOnly.isEmpty() && !textOnly.equals("![") && !textOnly.equals("!")) {
                lastAnchorText = textOnly.length() > 80 ? textOnly.substring(0, 80) : textOnly;
            }
        }
        return anchors;
    }

    public record ImageAnchor(int lineNo, String section, String anchorText) {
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
                                      List<DroppedImage> droppedImages, boolean split,
                                      List<Long> splitMaterialIds) {
        // 单 Markdown 导入沿用旧构造参数，拆分为默认 false。
        public ArchiveImportResult(Long materialId, String mdObjectKey, int keptImages,
                                   List<DroppedImage> droppedImages) {
            this(materialId, mdObjectKey, keptImages, droppedImages, false, List.of());
        }
    }

    public record ArchivePrepareResult(boolean handled, boolean split, List<Long> materialIds) {

        static ArchivePrepareResult notHandled() {
            return new ArchivePrepareResult(false, false, List.of());
        }

        static ArchivePrepareResult handled(Long materialId) {
            return new ArchivePrepareResult(true, false, List.of(materialId));
        }

        static ArchivePrepareResult split(List<Long> materialIds) {
            return new ArchivePrepareResult(true, true, List.copyOf(materialIds));
        }
    }
}
