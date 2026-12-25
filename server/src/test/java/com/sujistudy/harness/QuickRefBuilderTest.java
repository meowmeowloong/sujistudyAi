package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QuickRefBuilderTest {

    @Test
    void includesTableBlocksInQuickRefCandidates() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"),
                MaterialBlock.class);
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        Material lecture = new Material();
        lecture.setMaterialType(MaterialType.LECTURE_PDF);
        MaterialBlock table = pageBlock("吞吐量表示信道的实际传输速率。");
        table.setBlockType("TABLE");
        when(materialMapper.selectById(14L)).thenReturn(lecture);
        when(blockMapper.selectList(any())).thenReturn(List.of(table));

        assertEquals(List.of(new QuickRefBuilder.Candidate(table.getText(), "LECTURE_PAGE",
                        "{\"materialId\":14,\"page\":7}")),
                new QuickRefBuilder(materialMapper, blockMapper).candidates(List.of(14L)));
        var query = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(blockMapper).selectList(query.capture());
        query.getValue().getSqlSegment();
        assertTrue(query.getValue().getParamNameValuePairs().containsValue("TABLE"));
    }

    @Test
    void keepsOriginalSentencesWithKeywordsOrShortFormulas() {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        Material material = new Material();
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(materialMapper.selectById(14L)).thenReturn(material);
        when(blockMapper.selectList(any())).thenReturn(List.of(
                pageBlock("目录：第一章图的定义与基本性质。"),
                pageBlock("图的定义包含顶点和边，复习即可。"),
                pageBlock("带空格的公式。  "),
                pageBlock("定义。  图的定义  包含顶点和边。平均速度 = 路程 / 时间；"),
                pageBlock("图的基本性质与重要推论。" + ".".repeat(121) + "3\n"
                        + "  ：发送数据帧时间=帧长/接口速率\n"
                        + "这是一个非常重要的推论！过了一个周期后发送成功；不同数据交换方式的计算。")));

        assertEquals(List.of("图的定义  包含顶点和边。", "平均速度 = 路程 / 时间；", "这是一个非常重要的推论！"),
                new QuickRefBuilder(materialMapper, blockMapper).candidates(List.of(14L)).stream()
                        .map(QuickRefBuilder.Candidate::content).toList());
    }

    @Test
    void joinsSubjectlessDefinitionsToTheirBlockLabels() {
        assertEquals(List.of("机械特性：定义: 描述接口的物理形态和尺寸。", "定义: DTE 是数据终端设备。",
                        "定义: 描述接口的电气特性和参数。"),
                contents(pageBlock("机械特性：\n定义: 描述接口的物理形态和尺寸。\n定义: DTE 是数据终端设备。"),
                        pageBlock("定义: 描述接口的电气特性和参数。")));
    }

    @Test
    void discardsPureFormulasBeforeTakingTwoCandidatesPerBlock() {
        assertEquals(List.of("速率 = 比特数 / 时间。", "带宽表示信道的最高传输速率。", "吞吐量表示实际传输速率。"),
                contents(pageBlock("X(t) = Asin(2πft+Φ）\n速率 = ⽐特数 / 时间。带宽表示信道的最高传输速率。"
                                + "时延表示传输数据需要的时间。"),
                        pageBlock("吞吐量表示实际传输速率。")));
    }

    private static List<String> contents(MaterialBlock... blocks) {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        Material material = new Material();
        material.setMaterialType(MaterialType.LECTURE_PDF);
        when(materialMapper.selectById(14L)).thenReturn(material);
        when(blockMapper.selectList(any())).thenReturn(List.of(blocks));
        return new QuickRefBuilder(materialMapper, blockMapper).candidates(List.of(14L)).stream()
                .map(QuickRefBuilder.Candidate::content).toList();
    }

    @Test
    void keepsFirstOccurrenceWhenSentencesDifferOnlyInWhitespace() {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        Material lecture = new Material();
        lecture.setMaterialType(MaterialType.LECTURE_PDF);
        Material slide = new Material();
        slide.setMaterialType(MaterialType.SLIDE);
        MaterialBlock first = pageBlock("图的定义  包含所有顶点和边。");
        MaterialBlock second = new MaterialBlock();
        second.setSlideNo(5);
        second.setText("图的定义包含所有顶点和边。");
        when(materialMapper.selectById(14L)).thenReturn(lecture);
        when(materialMapper.selectById(3L)).thenReturn(slide);
        when(blockMapper.selectList(any())).thenReturn(List.of(first), List.of(second));

        assertEquals(List.of(new QuickRefBuilder.Candidate(
                        "图的定义  包含所有顶点和边。", "LECTURE_PAGE", "{\"materialId\":14,\"page\":7}")),
                new QuickRefBuilder(materialMapper, blockMapper).candidates(List.of(14L, 3L)));
    }

    @Test
    void coversAllLecturesAndVideosFairlyWithoutEarly400CapStarvation() {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper blockMapper = mock(MaterialBlockMapper.class);
        com.sujistudy.mapper.VideoSegmentMapper segmentMapper = mock(com.sujistudy.mapper.VideoSegmentMapper.class);
        com.sujistudy.mapper.VideoFrameMapper frameMapper = mock(com.sujistudy.mapper.VideoFrameMapper.class);

        java.util.List<Long> allIds = java.util.List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        for (long id = 1L; id <= 3L; id++) {
            Material lecture = new Material();
            lecture.setId(id);
            lecture.setMaterialType(id == 3L ? MaterialType.SLIDE : MaterialType.LECTURE_PDF);
            when(materialMapper.selectById(id)).thenReturn(lecture);
        }
        for (long id = 4L; id <= 8L; id++) {
            Material video = new Material();
            video.setId(id);
            video.setMaterialType(MaterialType.VIDEO);
            video.setDurationSec(3600);
            when(materialMapper.selectById(id)).thenReturn(video);
        }

        java.util.concurrent.atomic.AtomicInteger docCall = new java.util.concurrent.atomic.AtomicInteger();
        when(blockMapper.selectList(any())).thenAnswer(call -> {
            int idx = docCall.getAndIncrement();
            long mid = idx + 1L;
            int count = idx == 0 ? 450 : 60;
            java.util.List<MaterialBlock> blocks = new java.util.ArrayList<>(count);
            for (int p = 1; p <= count; p++) {
                MaterialBlock b = new MaterialBlock();
                if (mid == 3L) {
                    b.setSlideNo(p);
                } else {
                    b.setPageNo(p);
                }
                b.setText("材料" + mid + "第" + p + "页定理表示关键概念与性质。");
                blocks.add(b);
            }
            return blocks;
        });

        java.util.concurrent.atomic.AtomicInteger segCall = new java.util.concurrent.atomic.AtomicInteger();
        when(segmentMapper.selectList(any())).thenAnswer(call -> {
            long mid = 4L + segCall.getAndIncrement();
            java.util.List<com.sujistudy.entity.VideoSegment> segs = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                com.sujistudy.entity.VideoSegment s = new com.sujistudy.entity.VideoSegment();
                s.setStartMs(i * 80_000L);
                s.setEndMs(i * 80_000L + 20_000L);
                s.setText("视频" + mid + "第" + i + "段核心定义是指重要机制。");
                segs.add(s);
            }
            return segs;
        });
        java.util.concurrent.atomic.AtomicInteger frameCall = new java.util.concurrent.atomic.AtomicInteger();
        when(frameMapper.selectList(any())).thenAnswer(call -> {
            long mid = 4L + frameCall.getAndIncrement();
            com.sujistudy.entity.VideoFrame f = new com.sujistudy.entity.VideoFrame();
            f.setTsMs(3_400_000L);
            f.setText("视频" + mid + "结尾画面公式表示吞吐率 = 帧长 / 时间。");
            return List.of(f);
        });

        QuickRefBuilder builder = new QuickRefBuilder(materialMapper, blockMapper, segmentMapper, frameMapper);
        List<QuickRefBuilder.Candidate> candidates = builder.candidates(allIds);

        java.util.Set<String> coveredMaterials = new java.util.HashSet<>();
        java.util.Set<String> firstBatchMaterials = new java.util.HashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            String locator = candidates.get(i).locatorJson();
            for (Long id : allIds) {
                if (locator.contains("\"materialId\":" + id + ",")) {
                    coveredMaterials.add(String.valueOf(id));
                    if (i < 40) {
                        firstBatchMaterials.add(String.valueOf(id));
                    }
                }
            }
        }
        assertEquals(8, coveredMaterials.size(), "全部 8 份材料都应进入速查候选");
        assertEquals(8, firstBatchMaterials.size(), "首批 40 条候选应已轮询覆盖全部 8 份材料");
        assertTrue(candidates.stream().anyMatch(c -> c.content().contains("材料1第450页定理")),
                "大讲义末页速查候选应被均匀采样保留");
        assertTrue(candidates.stream().anyMatch(c -> "VIDEO_OCR".equals(c.evType()) && c.content().contains("视频8结尾画面公式")),
                "长视频末段画面速查候选应被保留");
    }

    private static MaterialBlock pageBlock(String text) {
        MaterialBlock block = new MaterialBlock();
        block.setPageNo(7);
        block.setText(text);
        return block;
    }
}
