package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.archive.ArchiveContentProcessor;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.storage.StorageProvider;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ArchiveImportServiceTest {

    private static final long MATERIAL_ID = 3L;
    private static final String ARCHIVE_KEY = "materials/3/materials/3/upload";

    private final MaterialMapper materialMapper = mock(MaterialMapper.class);
    private final MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
    private final StorageProvider storageProvider = mock(StorageProvider.class);
    private final MaterialService materialService = mock(MaterialService.class);
    private final ArchiveImportService service = new ArchiveImportService(
            materialMapper, blockMapper, storageProvider, new ArchiveContentProcessor(), materialService);
    private final Material material = new Material();

    @BeforeEach
    void setUp() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, Material.class);
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);
        material.setId(MATERIAL_ID);
        material.setObjectKey(ARCHIVE_KEY);
        material.setMaterialType(MaterialType.PAST_EXAM);
        material.setUserId(9L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "GBK"})
    void manuallyImportsChineseMarkdownAndReferencedImage(String encoding) throws IOException {
        byte[] image = imageBytes();
        byte[] archive = chineseArchive(Charset.forName(encoding), "# 课程讲义\n![示意](配图/示意图.png)", image);
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(materialMapper.update(isNull(), any())).thenReturn(1);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(archive));

        var result = service.importArchive(MATERIAL_ID);

        assertThat(result.mdObjectKey()).isEqualTo("materials/3/content.md");
        assertThat(result.keptImages()).isEqualTo(1);
        assertThat(result.droppedImages()).isEmpty();
        String imageKey = "materials/3/assets/___.png";
        verify(storageProvider).putObject(eq(imageKey), any(), eq((long) image.length), eq("image/png"));
        ArgumentCaptor<InputStream> markdown = ArgumentCaptor.forClass(InputStream.class);
        verify(storageProvider).putObject(eq(result.mdObjectKey()), markdown.capture(), anyLong(), eq("text/markdown"));
        assertThat(new String(markdown.getValue().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo("# 课程讲义\n![示意](" + imageKey + ")");
        ArgumentCaptor<MaterialBlock> savedImage = ArgumentCaptor.forClass(MaterialBlock.class);
        verify(blockMapper).insert(savedImage.capture());
        assertThat(savedImage.getValue().getText()).contains("示意图.png", imageKey);
        assertThat(savedImage.getValue().getBlockType()).isEqualTo("IMAGE");
        verify(materialMapper).update(isNull(), org.mockito.ArgumentMatchers.argThat(wrapper -> {
            var update = (LambdaUpdateWrapper<Material>) wrapper;
            update.getSqlSet();
            return update.getParamNameValuePairs().containsValue(MaterialPreprocessService.STATUS_READY);
        }));
    }

    @Test
    void leavesReplacementUntouchedWhenArchiveSourceChanges() throws IOException {
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(
                chineseArchive(Charset.forName("GBK"), "# 课程讲义", null)));
        when(materialMapper.update(isNull(), any())).thenReturn(0);

        assertThat(service.prepareUploadedArchive(material).handled()).isFalse();

        assertThat(material.getObjectKey()).isEqualTo(ARCHIVE_KEY);
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
        verifyNoInteractions(blockMapper);
    }

    @Test
    void returnsNotHandledForArchiveAlreadySplitAway() throws IOException {
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(null);

        assertThat(service.prepareUploadedArchive(material).handled()).isFalse();

        verify(storageProvider, never()).getObject(anyString());
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
        verifyNoInteractions(blockMapper, materialService);
    }

    @Test
    void splitsArchiveWithThreeMarkdownsIntoSeparateMaterials() throws IOException {
        byte[] image = imageBytes();
        Map<String, String> markdowns = new LinkedHashMap<>();
        markdowns.put("课程/03-第三章.md", "# 第三章\n![图](配图/示意图.png)");
        markdowns.put("课程/01-第一章.md", "# 第一章\n没有图片");
        markdowns.put("课程/02-第二章.md", "# 第二章");
        byte[] archive = archiveWithMarkdowns(markdowns, "课程/配图/示意图.png", image);

        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(archive));
        List<String> createdTitles = new ArrayList<>();
        when(materialService.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> {
                    createdTitles.add(invocation.getArgument(1));
                    long id = 100L + createdTitles.size();
                    Material created = new Material();
                    created.setId(id);
                    created.setTitle(invocation.getArgument(1));
                    created.setMaterialType(MaterialType.PAST_EXAM);
                    created.setUserId(9L);
                    return created;
                });

        var result = service.prepareUploadedArchive(material);

        assertThat(result.handled()).isTrue();
        assertThat(result.split()).isTrue();
        assertThat(result.materialIds()).containsExactly(101L, 102L, 103L);
        // 标题保留 .md 后缀，前端才能识别为 Markdown 材料并给出预览入口。
        assertThat(createdTitles).containsExactly("01-第一章.md", "02-第二章.md", "03-第三章.md");
        verify(materialService, times(3))
                .create(eq("PAST_EXAM"), anyString(), eq(9L));

        String chapterThreeKey = "materials/103/content.md";
        verify(storageProvider).putObject(eq("materials/103/assets/___.png"), any(), eq((long) image.length), eq("image/png"));
        for (long id : List.of(101L, 102L, 103L)) {
            verify(storageProvider).putObject(eq("materials/" + id + "/content.md"), any(), anyLong(), eq("text/markdown"));
        }
        verify(storageProvider).putObject(eq(chapterThreeKey), any(), anyLong(), eq("text/markdown"));

        List<LambdaUpdateWrapper<Material>> updates = captureUpdates(3);
        for (LambdaUpdateWrapper<Material> update : updates) {
            assertThat(update.getParamNameValuePairs().values())
                    .contains(MaterialPreprocessService.STATUS_READY)
                    .anyMatch(value -> value instanceof String text && text.endsWith("/content.md"));
        }

        verify(materialMapper, never()).delete(any());
        verify(materialService).delete(MATERIAL_ID, 9L);
        // 三条拆出材料各自清一次图片块；容器材料的块由删除逻辑处理。
        verify(blockMapper, times(3)).delete(argThat(wrapper -> true));
        verify(blockMapper).insert(any(MaterialBlock.class));
    }

    @Test
    void keepsSingleMarkdownArchiveAsOneMaterial() throws IOException {
        byte[] image = imageBytes();
        byte[] archive = chineseArchive(Charset.forName("UTF-8"), "# 课程讲义\n![示意](配图/示意图.png)", image);
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(archive));
        when(materialMapper.update(isNull(), any())).thenReturn(1);

        var result = service.prepareUploadedArchive(material);

        assertThat(result.handled()).isTrue();
        assertThat(result.split()).isFalse();
        assertThat(result.materialIds()).containsExactly(MATERIAL_ID);
        assertThat(material.getObjectKey()).isEqualTo(ARCHIVE_KEY + "/content.md");
        verifyNoInteractions(materialService);
        verify(materialMapper, never()).delete(any());
        verify(storageProvider, never()).deleteObject(anyString());
        verify(storageProvider, never()).deleteByPrefix(anyString());
    }

    @Test
    void rejectsArchiveWithTooManyEntries() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (int index = 0; index <= ArchiveImportService.MAX_ZIP_ENTRIES; index++) {
                zip.putNextEntry(new ZipEntry("notes/entry-" + index + ".md"));
                zip.write('#');
                zip.closeEntry();
            }
        }
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(bytes.toByteArray()));

        assertThatThrownBy(() -> service.importArchive(MATERIAL_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("条目数超过上限");
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
    }

    @Test
    void rejectsEntryBombExceedingMaxUncompressedEntrySize() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("notes/bomb.md"));
            byte[] chunk = new byte[64 * 1024];
            int remaining = ArchiveImportService.MAX_ENTRY_BYTES + 1;
            while (remaining > 0) {
                int toWrite = Math.min(chunk.length, remaining);
                zip.write(chunk, 0, toWrite);
                remaining -= toWrite;
            }
            zip.closeEntry();
        }
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(bytes.toByteArray()));

        assertThatThrownBy(() -> service.prepareUploadedArchive(material))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("体积超过上限");
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
        verifyNoInteractions(blockMapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"../secret.md", "课程/../../secret.md", "/etc/passwd.md"})
    void rejectsArchiveWithPathTraversalEntry(String entryName) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write("# evil".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        when(materialMapper.selectById(MATERIAL_ID)).thenReturn(material);
        when(storageProvider.getObject(ARCHIVE_KEY)).thenReturn(new ByteArrayInputStream(bytes.toByteArray()));

        assertThatThrownBy(() -> service.importArchive(MATERIAL_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法路径");
        verify(storageProvider, never()).putObject(anyString(), any(), anyLong(), anyString());
        verifyNoInteractions(blockMapper);
    }

    static byte[] chineseArchive(Charset charset, String markdown, byte[] image) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, charset)) {
            zip.putNextEntry(new ZipEntry("课程资料/讲义.md"));
            zip.write(markdown.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (image != null) {
                zip.putNextEntry(new ZipEntry("课程资料/配图/示意图.png"));
                zip.write(image);
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] archiveWithMarkdowns(Map<String, String> markdowns, String imageName, byte[] image)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> markdown : markdowns.entrySet()) {
                zip.putNextEntry(new ZipEntry(markdown.getKey()));
                zip.write(markdown.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(imageName));
            zip.write(image);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private List<LambdaUpdateWrapper<Material>> captureUpdates(int expected) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<Material>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(materialMapper, times(expected)).update(isNull(), captor.capture());
        return captor.getAllValues().stream()
                .map(wrapper -> (LambdaUpdateWrapper<Material>) wrapper)
                .toList();
    }

    private byte[] imageBytes() throws IOException {
        BufferedImage image = new BufferedImage(80, 80, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(7);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                image.setRGB(x, y, random.nextInt(0x1000000));
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }
}
