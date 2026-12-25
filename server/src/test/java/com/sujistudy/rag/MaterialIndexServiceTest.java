package com.sujistudy.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MaterialIndexServiceTest {

    private static final long MATERIAL_ID = 7L;

    private final MaterialMapper materials = mock(MaterialMapper.class);
    private final MaterialBlockMapper blocks = mock(MaterialBlockMapper.class);
    private final VideoSegmentMapper segments = mock(VideoSegmentMapper.class);
    private final EmbeddingClient embedding = mock(EmbeddingClient.class);
    private final QdrantClient qdrant = mock(QdrantClient.class);
    private final MaterialIndexService service = new MaterialIndexService(materials, blocks, segments,
            new ChunkingService(), embedding, qdrant);

    @BeforeAll
    static void initTableMetadata() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        TableInfoHelper.initTableInfo(assistant, MaterialBlock.class);
        TableInfoHelper.initTableInfo(assistant, VideoSegment.class);
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"LECTURE_PDF", "SLIDE"})
    void indexesDocumentBlocks(MaterialType type) {
        givenMaterial(type);
        String text = "向量索引支持课程问答。";
        MaterialBlock rawImage = block(13L, "{\"objectKey\":\"materials/7/assets/raw.png\"}");
        rawImage.setBlockType("IMAGE");
        MaterialBlock ocrImage = block(14L, "{\"objectKey\":\"materials/7/assets/q.png\",\"section\":\"CRC\",\"ocrText\":\"求生成多项式\"}");
        ocrImage.setBlockType("IMAGE");
        when(blocks.selectList(any())).thenReturn(List.of(block(11L, text), block(12L, "  \n"), rawImage, ocrImage));
        String expectedOcrText = "[图片识别 · CRC]\n求生成多项式";
        var vectors = List.of(new float[1024], new float[1024]);
        when(embedding.embed(List.of(text, expectedOcrText))).thenReturn(vectors);

        assertThat(service.indexMaterial(MATERIAL_ID)).isEqualTo(2);

        var query = ArgumentCaptor.<LambdaQueryWrapper<MaterialBlock>>captor();
        var chunks = ArgumentCaptor.<List<Chunk>>captor();
        var order = inOrder(materials, blocks, qdrant, embedding);
        order.verify(materials).selectById(MATERIAL_ID);
        order.verify(blocks).selectList(query.capture());
        order.verify(qdrant).ensureCollection();
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        order.verify(embedding).embed(List.of(text, expectedOcrText));
        order.verify(qdrant).upsert(chunks.capture(), eq(vectors));
        assertMaterialScope(query.getValue());
        assertThat(chunks.getValue()).extracting(Chunk::sourceId).containsExactly(11L, 14L);
        assertThat(chunks.getValue()).extracting(Chunk::text).containsExactly(text, expectedOcrText);
        verifyNoInteractions(segments);
    }

    @Test
    void indexesVideoSegmentsInOrder() {
        givenMaterial(MaterialType.VIDEO);
        var first = segment(21L, 0L, "第一段");
        var second = segment(22L, 1000L, "第二段");
        when(segments.selectList(any())).thenReturn(List.of(first, second));
        var texts = List.of(first.getText(), second.getText());
        var vectors = List.of(new float[1024], new float[1024]);
        when(embedding.embed(texts)).thenReturn(vectors);

        assertThat(service.indexMaterial(MATERIAL_ID)).isEqualTo(2);

        var query = ArgumentCaptor.<LambdaQueryWrapper<VideoSegment>>captor();
        verify(segments).selectList(query.capture());
        assertMaterialScope(query.getValue());
        var chunks = ArgumentCaptor.<List<Chunk>>captor();
        verify(qdrant).upsert(chunks.capture(), eq(vectors));
        assertThat(chunks.getValue()).extracting(Chunk::chunkType).containsOnly(Chunk.ChunkType.SEGMENT);
        assertThat(chunks.getValue()).extracting(Chunk::sourceId).containsExactly(21L, 22L);
        verifyNoInteractions(blocks);
    }

    @Test
    void clearsOldPointsWhenAllDocumentBlocksAreBlank() {
        givenMaterial(MaterialType.LECTURE_PDF);
        when(blocks.selectList(any())).thenReturn(List.of(block(11L, "\n \t")));

        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();

        var order = inOrder(qdrant);
        order.verify(qdrant).ensureCollection();
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        order.verifyNoMoreInteractions();
        verifyNoInteractions(embedding, segments);
    }

    @ParameterizedTest
    @EnumSource(value = MaterialType.class, names = {"QUIZ", "ASSIGNMENT", "PAST_EXAM"})
    void indexesQuestionMaterialsIncludingOcrImages(MaterialType type) {
        givenMaterial(type);
        MaterialBlock stem = block(21L, "1. 简述三次握手");
        MaterialBlock ocr = block(22L, "{\"objectKey\":\"materials/7/assets/q.png\",\"ocrText\":\"2. 求最小帧长\"}");
        ocr.setBlockType("IMAGE");
        when(blocks.selectList(any())).thenReturn(List.of(stem, ocr));
        String expectedOcr = "[图片识别文字]\n2. 求最小帧长";
        var vectors = List.of(new float[1024], new float[1024]);
        when(embedding.embed(List.of("1. 简述三次握手", expectedOcr))).thenReturn(vectors);

        assertThat(service.indexMaterial(MATERIAL_ID)).isEqualTo(2);

        verify(qdrant).ensureCollection();
        verify(qdrant).deleteByMaterial(MATERIAL_ID);
        verify(qdrant).upsert(any(), eq(vectors));
        verifyNoInteractions(segments);
    }

    @Test
    void skipsMissingMaterial() {
        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();

        verifyNoInteractions(blocks, segments, embedding, qdrant);
    }

    @Test
    void returnsZeroWhenEmbeddingFails() {
        givenMaterial(MaterialType.VIDEO);
        when(segments.selectList(any())).thenReturn(List.of(segment(21L, 0L, "第一段")));
        when(embedding.embed(List.of("第一段"))).thenThrow(new IllegalStateException("embedding unavailable"));

        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();

        verify(qdrant).deleteByMaterial(MATERIAL_ID);
        verify(qdrant, never()).upsert(any(), any());
    }

    @Test
    void attemptsCleanupAfterUpsertFailsAndPreservesOriginalFailure() {
        givenMaterial(MaterialType.VIDEO);
        when(segments.selectList(any())).thenReturn(List.of(segment(21L, 0L, "第一段")));
        when(embedding.embed(List.of("第一段"))).thenReturn(List.of(new float[1024]));
        var writeFailure = new RagUnavailableException("写入失败");
        var cleanupFailure = new RagUnavailableException("回删失败");
        doThrow(writeFailure).when(qdrant).upsert(any(), any());
        doNothing().doThrow(cleanupFailure).when(qdrant).deleteByMaterial(MATERIAL_ID);

        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();

        var order = inOrder(qdrant);
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        order.verify(qdrant).upsert(any(), any());
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        assertThat(writeFailure.getSuppressed()).containsExactly(cleanupFailure);
    }

    @Test
    void bindsMaterialOwnerIntoUserContextWhenContextIsEmptyAndRestoresAfterwards() {
        Material material = new Material();
        material.setId(MATERIAL_ID);
        material.setUserId(88L);
        material.setMaterialType(MaterialType.VIDEO);
        when(materials.selectById(MATERIAL_ID)).thenReturn(material);
        when(segments.selectList(any())).thenReturn(List.of(segment(21L, 0L, "第一段")));
        when(embedding.embed(List.of("第一段"))).thenAnswer(invocation -> {
            assertThat(UserContext.current()).isEqualTo(88L);
            return List.of(new float[1024]);
        });

        assertThat(service.indexMaterial(MATERIAL_ID)).isEqualTo(1);
        assertThat(UserContext.current()).isNull();
    }

    @Test
    void indexesDifferentMaterialsConcurrentlyWithPerMaterialLocks() throws Exception {
        when(materials.selectById(anyLong())).thenAnswer(invocation -> {
            Material material = new Material();
            material.setId(invocation.getArgument(0));
            material.setMaterialType(MaterialType.VIDEO);
            return material;
        });
        when(segments.selectList(any())).thenAnswer(invocation -> {
            VideoSegment segment = new VideoSegment();
            segment.setId(21L);
            segment.setMaterialId(MATERIAL_ID);
            segment.setStartMs(0L);
            segment.setEndMs(1000L);
            segment.setText("第一段");
            return List.of(segment);
        });
        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        when(embedding.embed(any())).thenAnswer(invocation -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            bothEntered.countDown();
            assertThat(bothEntered.await(3, TimeUnit.SECONDS)).isTrue();
            active.decrementAndGet();
            return List.of(new float[1024]);
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = executor.submit(() -> service.indexMaterial(7L));
            Future<Integer> second = executor.submit(() -> service.indexMaterial(8L));

            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }

        assertThat(maxActive.get()).isEqualTo(2);
        assertThat(service.trackedLockCount()).isZero();
        verify(qdrant, times(2)).upsert(any(), any());
    }

    @Test
    void serializesConcurrentIndexingOfTheSameMaterial() throws Exception {
        givenMaterial(MaterialType.VIDEO);
        when(segments.selectList(any())).thenReturn(List.of(segment(21L, 0L, "第一段")));
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        when(embedding.embed(any())).thenAnswer(invocation -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            if (firstEntered.getCount() > 0) {
                firstEntered.countDown();
                assertThat(releaseFirst.await(3, TimeUnit.SECONDS)).isTrue();
            }
            active.decrementAndGet();
            return List.of(new float[1024]);
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = executor.submit(() -> service.indexMaterial(MATERIAL_ID));
            assertThat(firstEntered.await(3, TimeUnit.SECONDS)).isTrue();
            Future<Integer> second = executor.submit(() -> service.indexMaterial(MATERIAL_ID));
            Thread.sleep(150);
            assertThat(second.isDone()).isFalse();
            assertThat(maxActive.get()).isEqualTo(1);
            releaseFirst.countDown();

            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }

        assertThat(maxActive.get()).isEqualTo(1);
        assertThat(service.trackedLockCount()).isZero();
        verify(qdrant, times(2)).deleteByMaterial(MATERIAL_ID);
        verify(qdrant, times(2)).upsert(any(), any());
    }

    @Test
    void reclaimsTheMaterialLockAfterFailureAndAllowsRetryFromAnotherThread() throws Exception {
        givenMaterial(MaterialType.VIDEO);
        String text = "第一段";
        when(segments.selectList(any())).thenReturn(List.of(segment(21L, 0L, text)));
        var vectors = List.of(new float[1024]);
        when(embedding.embed(List.of(text))).thenThrow(new RagUnavailableException("向量不可用")).thenReturn(vectors);

        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();
        assertThat(service.trackedLockCount()).isZero();
        verify(qdrant, never()).upsert(any(), any());

        ExecutorService retryWorker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "material-index-retry");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<Integer> retry = retryWorker.submit(() -> service.indexMaterial(MATERIAL_ID));
            assertThat(retry.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        } finally {
            retryWorker.shutdownNow();
        }

        assertThat(service.trackedLockCount()).isZero();
        verify(qdrant, times(2)).deleteByMaterial(MATERIAL_ID);
        verify(qdrant).upsert(any(), eq(vectors));
    }

    private void givenMaterial(MaterialType type) {
        Material material = new Material();
        material.setId(MATERIAL_ID);
        material.setMaterialType(type);
        when(materials.selectById(MATERIAL_ID)).thenReturn(material);
    }

    private static MaterialBlock block(long id, String text) {
        MaterialBlock block = new MaterialBlock();
        block.setId(id);
        block.setMaterialId(MATERIAL_ID);
        block.setBlockType("PARAGRAPH");
        block.setPageNo(1);
        block.setBlockIndex((int) id);
        block.setText(text);
        return block;
    }

    private static VideoSegment segment(long id, long startMs, String text) {
        VideoSegment segment = new VideoSegment();
        segment.setId(id);
        segment.setMaterialId(MATERIAL_ID);
        segment.setStartMs(startMs);
        segment.setEndMs(startMs + 1000);
        segment.setText(text);
        return segment;
    }

    private static void assertMaterialScope(LambdaQueryWrapper<?> query) {
        assertThat(query.getSqlSegment()).contains("material_id =");
        assertThat(query.getParamNameValuePairs()).containsValue(MATERIAL_ID);
    }
}
