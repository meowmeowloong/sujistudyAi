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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        when(blocks.selectList(any())).thenReturn(List.of(block(11L, text), block(12L, "  \n")));
        var vectors = List.of(new float[1024]);
        when(embedding.embed(List.of(text))).thenReturn(vectors);

        assertThat(service.indexMaterial(MATERIAL_ID)).isEqualTo(1);

        var query = ArgumentCaptor.<LambdaQueryWrapper<MaterialBlock>>captor();
        var chunks = ArgumentCaptor.<List<Chunk>>captor();
        var order = inOrder(materials, blocks, qdrant, embedding);
        order.verify(materials).selectById(MATERIAL_ID);
        order.verify(blocks).selectList(query.capture());
        order.verify(qdrant).ensureCollection();
        order.verify(qdrant).deleteByMaterial(MATERIAL_ID);
        order.verify(embedding).embed(List.of(text));
        order.verify(qdrant).upsert(chunks.capture(), eq(vectors));
        assertMaterialScope(query.getValue());
        assertThat(query.getValue().getSqlSegment()).contains("block_type <>");
        assertThat(query.getValue().getParamNameValuePairs()).containsValue("IMAGE");
        assertThat(chunks.getValue()).singleElement().satisfies(chunk -> {
            assertThat(chunk.chunkType()).isEqualTo(Chunk.ChunkType.BLOCK);
            assertThat(chunk.sourceId()).isEqualTo(11L);
            assertThat(chunk.text()).isEqualTo(text);
        });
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
    void skipsQuestionMaterials(MaterialType type) {
        givenMaterial(type);

        assertThat(service.indexMaterial(MATERIAL_ID)).isZero();

        verifyNoInteractions(blocks, segments, embedding, qdrant);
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
