package com.sujistudy.harness;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.AgentRun;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackContrastEvidence;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.VideoFrame;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.PointSupplementMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.VideoFrameMapper;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.service.EvidenceValidator;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.HarnessProducer;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PackCache;
import com.sujistudy.service.PackService;
import com.sujistudy.service.QuotaService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MultiMaterialFullPipelineTest {

    private static final Pattern MATERIAL_HEADER = Pattern.compile("materialId=(\\d+)");
    private static final Pattern ALIGN_POINT = Pattern.compile("^P(\\d+):\\s*(.+)$");
    private static final Pattern ALIGN_EVIDENCE = Pattern.compile("^E(\\d+):\\s*(.+)$");
    private static final Pattern WRITER_POINT = Pattern.compile("^考点:\\s*(.+)$");
    private static final Pattern QUICK_REF_ITEM = Pattern.compile("^C(\\d+):\\s*(.+)$");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void initMyBatisMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "test");
        for (Class<?> entity : List.of(Material.class, MaterialBlock.class, Question.class,
                VideoSegment.class, VideoFrame.class, HarnessRun.class, AgentRun.class,
                Pack.class, PackPoint.class, PackEvidence.class, PackQuickRef.class,
                PackContrast.class, PackContrastEvidence.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @Test
    void fullPipelineCoversAllFiveLongVideosThreeMultiPageLecturesAndExamWithoutTruncation() throws Exception {
        // 准备 5 个长视频 (1..5) + 3 份多页讲义/课件 (6..8) + 1 份大题库 (9)
        List<Long> allMaterialIds = List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
        Map<Long, Material> materials = new LinkedHashMap<>();
        Map<Long, List<VideoSegment>> videoSegments = new LinkedHashMap<>();
        Map<Long, List<VideoFrame>> videoFrames = new LinkedHashMap<>();
        Map<Long, List<MaterialBlock>> lectureBlocks = new LinkedHashMap<>();
        Map<Long, List<Question>> questionBanks = new LinkedHashMap<>();

        Map<Long, String> uniqueTopics = Map.of(
                1L, "布隆过滤器误判率",
                2L, "红黑树左旋平衡",
                3L, "拉格朗日乘数条件",
                4L, "贝叶斯后验更新",
                5L, "迪杰斯特拉松弛法",
                6L, "拥塞控制慢启动阈值",
                7L, "虚拟内存页面置换",
                8L, "事务两阶段提交协议",
                9L, "傅里叶变换频谱卷积"
        );

        for (long vid = 1L; vid <= 5L; vid++) {
            Material m = new Material();
            m.setId(vid);
            m.setTitle("课程录像第" + vid + "讲");
            m.setMaterialType(MaterialType.VIDEO);
            m.setDurationSec(3600);
            m.setStatus("READY");
            materials.put(vid, m);

            List<VideoSegment> segs = new ArrayList<>();
            for (int i = 0; i < 120; i++) {
                VideoSegment seg = new VideoSegment();
                seg.setId(vid * 1000 + i);
                seg.setMaterialId(vid);
                seg.setStartMs(i * 30_000L);
                seg.setEndMs(i * 30_000L + 20_000L);
                if (i == 110) {
                    seg.setText("本节重点：" + uniqueTopics.get(vid) + "是指在课程后半段推导的核心机制。");
                } else {
                    seg.setText("录像" + vid + "第" + i + "段常规背景铺垫内容" + "讲".repeat(110));
                }
                segs.add(seg);
            }
            videoSegments.put(vid, segs);

            List<VideoFrame> frames = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                VideoFrame frame = new VideoFrame();
                frame.setId(vid * 1000 + i);
                frame.setMaterialId(vid);
                frame.setTsMs(i * 42_000L);
                if (i == 75) {
                    frame.setText("板书结论：" + uniqueTopics.get(vid) + "公式表示关键边界条件。");
                } else {
                    frame.setText("录像" + vid + "第" + i + "帧板书示意内容" + "图".repeat(60));
                }
                frames.add(frame);
            }
            videoFrames.put(vid, frames);
        }

        for (long lid = 6L; lid <= 8L; lid++) {
            Material m = new Material();
            m.setId(lid);
            m.setTitle("核心讲义第" + (lid - 5) + "册");
            m.setMaterialType(lid == 8L ? MaterialType.SLIDE : MaterialType.LECTURE_PDF);
            m.setPageCount(60);
            m.setStatus("READY");
            materials.put(lid, m);

            List<MaterialBlock> blocks = new ArrayList<>();
            for (int p = 1; p <= 60; p++) {
                MaterialBlock block = new MaterialBlock();
                block.setId(lid * 1000 + p);
                block.setMaterialId(lid);
                block.setBlockType("PARAGRAPH");
                block.setBlockIndex(p);
                if (lid == 8L) {
                    block.setSlideNo(p);
                } else {
                    block.setPageNo(p);
                }
                if (p == 58) {
                    block.setText("末章核心定理：" + uniqueTopics.get(lid) + "是指系统保证一致性的关键性质。");
                } else {
                    block.setText("讲义" + lid + "第" + p + "页基础知识定义表示常见推导过程" + "文".repeat(220));
                }
                blocks.add(block);
            }
            lectureBlocks.put(lid, blocks);
        }

        Material exam = new Material();
        exam.setId(9L);
        exam.setTitle("2025期末真题卷");
        exam.setMaterialType(MaterialType.PAST_EXAM);
        exam.setStatus("READY");
        materials.put(9L, exam);

        List<Question> questions = new ArrayList<>();
        for (int q = 1; q <= 65; q++) {
            Question question = new Question();
            question.setId(9000L + q);
            question.setMaterialId(9L);
            question.setQuestionNo(String.valueOf(q));
            question.setBlockIndex(q);
            if (q == 62) {
                question.setStem("真题压轴题：请证明" + uniqueTopics.get(9L) + "在时域与频域的对应性质。");
            } else {
                question.setStem("2025期末真题第" + q + "题常规概念辨析与基础计算题干。");
            }
            questions.add(question);
        }
        questionBanks.put(9L, questions);

        MaterialMapper materialMapper = mock(MaterialMapper.class);
        MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
        QuestionMapper questionMapper = mock(QuestionMapper.class);
        VideoSegmentMapper videoSegmentMapper = mock(VideoSegmentMapper.class);
        VideoFrameMapper videoFrameMapper = mock(VideoFrameMapper.class);

        when(materialMapper.selectById(any())).thenAnswer(call -> materials.get(call.getArgument(0)));
        when(videoSegmentMapper.selectList(any())).thenAnswer(call -> {
            Long mid = extractMaterialId(call.getArgument(0), materials.keySet());
            return videoSegments.getOrDefault(mid, List.of());
        });
        when(videoFrameMapper.selectList(any())).thenAnswer(call -> {
            Long mid = extractMaterialId(call.getArgument(0), materials.keySet());
            return videoFrames.getOrDefault(mid, List.of());
        });
        when(materialBlockMapper.selectList(any())).thenAnswer(call -> {
            Long mid = extractMaterialId(call.getArgument(0), materials.keySet());
            return lectureBlocks.getOrDefault(mid, List.of());
        });
        when(questionMapper.selectList(any())).thenAnswer(call -> {
            Long mid = extractMaterialId(call.getArgument(0), materials.keySet());
            return questionBanks.getOrDefault(mid, List.of());
        });
        when(questionMapper.selectCount(any())).thenReturn(1L);

        List<String> plannerPrompts = Collections.synchronizedList(new ArrayList<>());
        LlmSupport llmSupport = mock(LlmSupport.class);
        when(llmSupport.completeJson(anyString())).thenAnswer(call -> {
            String prompt = call.getArgument(0);
            if (prompt.contains("你是备考资料整理助手")) {
                plannerPrompts.add(prompt);
                return respondPlanner(prompt, uniqueTopics);
            }
            if (prompt.contains("你是备考课程大纲编辑")) {
                var root = objectMapper.createObjectNode();
                var sections = root.putArray("sections");
                var section = sections.addObject();
                section.put("title", "课程核心章节");
                var ids = section.putArray("ids");
                for (String line : prompt.split("\n")) {
                    int bar = line.indexOf(" | ");
                    if (bar > 0) {
                        String prefix = line.substring(0, bar).strip();
                        if (prefix.matches("\\d+")) {
                            ids.add(Integer.parseInt(prefix));
                        }
                    }
                }
                return root;
            }
            if (prompt.contains("为每个考点从它自己的候选中选择最多 2 条")) {
                return respondAligner(prompt);
            }
            if (prompt.contains("你是复习笔记撰写者")) {
                return respondWriter(prompt);
            }
            if (prompt.contains("只挑选真正适合考前速查表")) {
                return respondQuickRef(prompt);
            }
            if (prompt.contains("最容易被混淆的相似概念配对")) {
                return objectMapper.readTree("{\"contrasts\":[]}");
            }
            throw new AssertionError("未知提示词: " + prompt.substring(0, Math.min(80, prompt.length())));
        });

        EvidenceValidator validator = new EvidenceValidator(materialMapper, materialBlockMapper, questionMapper);
        QuickRefBuilder quickRefBuilder = new QuickRefBuilder(
                materialMapper, materialBlockMapper, videoSegmentMapper, videoFrameMapper);

        PlannerAgent planner = new PlannerAgent(materialMapper, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper, llmSupport);
        HarvesterAgent harvester = new HarvesterAgent(materialMapper, materialBlockMapper, questionMapper,
                videoSegmentMapper, videoFrameMapper);
        AlignerAgent aligner = new AlignerAgent(llmSupport);
        WriterAgent writer = new WriterAgent(llmSupport);
        CriticAgent critic = new CriticAgent();
        ExaminerAgent examiner = new ExaminerAgent(llmSupport, validator, quickRefBuilder);

        PackMapper packMapper = mock(PackMapper.class);
        PackPointMapper packPointMapper = mock(PackPointMapper.class);
        PackEvidenceMapper packEvidenceMapper = mock(PackEvidenceMapper.class);
        PackQuickRefMapper packQuickRefMapper = mock(PackQuickRefMapper.class);
        PackContrastMapper packContrastMapper = mock(PackContrastMapper.class);
        PackContrastEvidenceMapper packContrastEvidenceMapper = mock(PackContrastEvidenceMapper.class);
        PointSupplementMapper pointSupplementMapper = mock(PointSupplementMapper.class);
        PackCache packCache = mock(PackCache.class);

        AtomicLong nextPackId = new AtomicLong(100L);
        AtomicLong nextPointId = new AtomicLong(1000L);
        List<PackPoint> persistedPoints = new ArrayList<>();
        List<PackEvidence> persistedEvidences = new ArrayList<>();
        List<PackQuickRef> persistedQuickRefs = new ArrayList<>();

        when(packMapper.insert(any(Pack.class))).thenAnswer(call -> {
            Pack p = call.getArgument(0);
            p.setId(nextPackId.getAndIncrement());
            return 1;
        });
        when(packPointMapper.insert(any(PackPoint.class))).thenAnswer(call -> {
            PackPoint p = call.getArgument(0);
            p.setId(nextPointId.getAndIncrement());
            persistedPoints.add(p);
            return 1;
        });
        when(packEvidenceMapper.insert(any(PackEvidence.class))).thenAnswer(call -> {
            persistedEvidences.add(call.getArgument(0));
            return 1;
        });
        when(packQuickRefMapper.insert(any(PackQuickRef.class))).thenAnswer(call -> {
            persistedQuickRefs.add(call.getArgument(0));
            return 1;
        });

        PackService packService = new PackService(packMapper, packPointMapper, packEvidenceMapper, validator,
                packQuickRefMapper, packContrastMapper, packContrastEvidenceMapper, pointSupplementMapper, packCache);

        HarnessRunMapper harnessRunMapper = mock(HarnessRunMapper.class);
        AgentRunMapper agentRunMapper = mock(AgentRunMapper.class);
        List<AgentRun> stepRows = new ArrayList<>();
        when(agentRunMapper.insert(any(AgentRun.class))).thenAnswer(call -> {
            AgentRun row = call.getArgument(0);
            stepRows.add(row);
            return 1;
        });
        when(agentRunMapper.selectList(any())).thenReturn(List.of());

        HarnessRun run = new HarnessRun();
        run.setRunId("run-multi-full");
        run.setUserId(7L);
        run.setStatus("PENDING");
        run.setMaterialIds(allMaterialIds.stream().map(String::valueOf).collect(Collectors.joining(",")));
        run.setForceFailBatch(false);
        run.setAttempts(0);
        when(harnessRunMapper.selectOne(any())).thenReturn(run);

        HarnessOrchestrator orchestrator = new HarnessOrchestrator(
                harnessRunMapper, agentRunMapper,
                List.of(planner, harvester, aligner, writer, critic, examiner),
                mock(HarnessProducer.class), packService, mock(MaterialService.class),
                mock(QuotaService.class), TransactionOperations.withoutTransaction());

        StartResult result = orchestrator.processRun(new RunMessage("run-multi-full", false));

        // 1. 整体运行成功
        assertEquals("DONE", result.status());

        // 2. Planner 纳入全部 9 份材料（且分批不超单次上下文预算）
        assertTrue(plannerPrompts.size() >= 2, "多视频多讲义应分批规划");
        String allPlannerPromptText = String.join("\n", plannerPrompts);
        for (String prompt : plannerPrompts) {
            assertTrue(prompt.length() <= PlannerAgent.MAX_BATCH_CONTEXT_CHARS + 2_000,
                    "单批规划 prompt 超过上下文预算: " + prompt.length());
        }
        for (Long id : allMaterialIds) {
            assertTrue(allPlannerPromptText.contains("materialId=" + id),
                    "Planner 遗漏材料 materialId=" + id);
        }
        for (long vid = 1L; vid <= 5L; vid++) {
            assertTrue(allPlannerPromptText.contains("录像" + vid + "第119段"),
                    "Planner 遗漏长视频末段语音 materialId=" + vid);
            assertTrue(allPlannerPromptText.contains("录像" + vid + "第79帧"),
                    "Planner 遗漏长视频末段画面 materialId=" + vid);
        }
        for (long lid = 6L; lid <= 8L; lid++) {
            assertTrue(allPlannerPromptText.contains("讲义" + lid + "第60页"),
                    "Planner 遗漏多页讲义末页 materialId=" + lid);
        }
        assertTrue(allPlannerPromptText.contains("题号:65"), "Planner 遗漏题库第 65 题");

        // 3. Harvester 采到全部 9 份材料证据，且覆盖长视频中后段语音/画面、讲义末页和题库后段
        AgentRun harvesterStep = stepRows.stream()
                .filter(row -> "HARVESTER".equals(row.getRole())).findFirst().orElseThrow();
        JsonNode harvestedEvidence = objectMapper.readTree(harvesterStep.getOutputJson());
        assertTrue(harvestedEvidence.size() > 120, "多视频多讲义全量证据应远超旧 120 上限");
        Set<Long> harvestedMaterials = new LinkedHashSet<>();
        Set<Long> lateAsrVideos = new LinkedHashSet<>();
        Set<Long> lateOcrVideos = new LinkedHashSet<>();
        Set<Long> lateLecturePages = new LinkedHashSet<>();
        boolean harvestedQuestion62 = false;
        for (JsonNode item : harvestedEvidence) {
            long mid = Long.parseLong(item.path("materialId").asText());
            harvestedMaterials.add(mid);
            String evType = item.path("evType").asText();
            JsonNode locator = objectMapper.readTree(item.path("locatorJson").asText());
            if ("VIDEO_ASR".equals(evType) && locator.path("startMs").asLong() >= 1_800_000L) {
                lateAsrVideos.add(mid);
            }
            if ("VIDEO_OCR".equals(evType) && locator.path("startMs").asLong() >= 1_800_000L) {
                lateOcrVideos.add(mid);
            }
            if ("LECTURE_PAGE".equals(evType) && locator.path("page").asInt() >= 58) {
                lateLecturePages.add(mid);
            }
            if ("PAST_EXAM".equals(evType) && "62".equals(locator.path("question").asText())) {
                harvestedQuestion62 = true;
            }
        }
        assertEquals(Set.copyOf(allMaterialIds), harvestedMaterials, "Harvester 必须覆盖全部 9 份材料");
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), lateAsrVideos, "全部 5 个长视频的后半段语音必须被采集");
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), lateOcrVideos, "全部 5 个长视频的后半段画面必须被采集");
        assertEquals(Set.of(6L, 7L, 8L), lateLecturePages, "全部 3 份多页讲义的末章页码必须被采集");
        assertTrue(harvestedQuestion62, "题库第 62 题必须被采集");

        // 4. Aligner 在全量证据上保留全部 9 份材料（突破旧 120 条截断）
        AgentRun alignerStep = stepRows.stream()
                .filter(row -> "ALIGNER".equals(row.getRole())).findFirst().orElseThrow();
        JsonNode aligned = objectMapper.readTree(alignerStep.getOutputJson());
        Set<Long> alignedMaterials = new LinkedHashSet<>();
        for (JsonNode point : aligned) {
            for (JsonNode ev : point.path("evidence")) {
                alignedMaterials.add(Long.parseLong(ev.path("materialId").asText()));
            }
        }
        assertEquals(Set.copyOf(allMaterialIds), alignedMaterials, "Aligner 必须保留全部 9 份材料的证据");

        // 5. QuickRefBuilder & PackQuickRef 覆盖全部 5 个视频与 3 份讲义/课件
        List<QuickRefBuilder.Candidate> quickRefCandidates = quickRefBuilder.candidates(allMaterialIds);
        Set<Long> quickRefCandidateMaterials = extractLocatorMaterialIds(
                quickRefCandidates.stream().map(QuickRefBuilder.Candidate::locatorJson).toList());
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), quickRefCandidateMaterials,
                "QuickRefBuilder 必须覆盖全部 5 个视频与 3 份讲义/课件");

        Set<Long> persistedQuickRefMaterials = extractLocatorMaterialIds(
                persistedQuickRefs.stream().map(PackQuickRef::getLocatorJson).toList());
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L), persistedQuickRefMaterials,
                "最终速查表必须覆盖全部 5 个视频与 3 份讲义/课件");

        // 6. 最终落库的复习笔记与考点证据覆盖全部 9 份勾选材料，且全部通过 EvidenceValidator 校验
        assertFalse(persistedPoints.isEmpty());
        Set<Long> persistedEvidenceMaterials = extractLocatorMaterialIds(
                persistedEvidences.stream().map(PackEvidence::getLocatorJson).toList());
        assertEquals(Set.copyOf(allMaterialIds), persistedEvidenceMaterials,
                "最终复习笔记的考点证据必须覆盖全部 9 份勾选材料");
        assertTrue(persistedEvidences.stream().allMatch(ev -> "DONE".equals(ev.getStatus())),
                "全部落库证据应通过定位校验");
        for (Long id : allMaterialIds) {
            String topic = uniqueTopics.get(id);
            assertTrue(persistedPoints.stream().anyMatch(p -> topic.equals(p.getPointName())),
                    "最终复习笔记缺少来自 materialId=" + id + " 的考点：" + topic);
        }
    }

    private JsonNode respondPlanner(String prompt, Map<Long, String> uniqueTopics) {
        var root = objectMapper.createObjectNode();
        var sections = root.putArray("sections");
        Set<Long> batchMaterials = new LinkedHashSet<>();
        Matcher m = MATERIAL_HEADER.matcher(prompt);
        while (m.find()) {
            batchMaterials.add(Long.parseLong(m.group(1)));
        }
        var section = sections.addObject();
        section.put("title", "课程核心章节");
        var points = section.putArray("points");
        for (Long mid : batchMaterials) {
            String topic = uniqueTopics.get(mid);
            if (topic != null) {
                points.add(topic);
            }
        }
        return root;
    }

    private JsonNode respondAligner(String prompt) {
        var root = objectMapper.createObjectNode();
        var alignments = root.putArray("alignments");
        int currentPointIndex = -1;
        String currentPointName = "";
        List<int[]> currentCandidates = new ArrayList<>();
        List<String> currentSnippets = new ArrayList<>();

        for (String line : prompt.split("\n")) {
            Matcher pm = ALIGN_POINT.matcher(line);
            if (pm.matches()) {
                flushAlignment(alignments, currentPointIndex, currentPointName, currentCandidates, currentSnippets);
                currentPointIndex = Integer.parseInt(pm.group(1));
                currentPointName = pm.group(2).strip();
                currentCandidates.clear();
                currentSnippets.clear();
                continue;
            }
            Matcher em = ALIGN_EVIDENCE.matcher(line);
            if (em.matches() && currentPointIndex >= 0) {
                currentCandidates.add(new int[]{Integer.parseInt(em.group(1))});
                currentSnippets.add(em.group(2));
            }
        }
        flushAlignment(alignments, currentPointIndex, currentPointName, currentCandidates, currentSnippets);
        return root;
    }

    private void flushAlignment(com.fasterxml.jackson.databind.node.ArrayNode alignments,
                                int pointIndex, String pointName,
                                List<int[]> candidateIds, List<String> snippets) {
        if (pointIndex < 0) {
            return;
        }
        var item = alignments.addObject();
        item.put("index", pointIndex);
        var picks = item.putArray("evidenceIndexes");
        for (int i = 0; i < candidateIds.size(); i++) {
            if (snippets.get(i).contains(pointName)) {
                picks.add(candidateIds.get(i)[0]);
                if (picks.size() == 2) {
                    break;
                }
            }
        }
        if (picks.isEmpty() && !candidateIds.isEmpty()) {
            picks.add(candidateIds.get(0)[0]);
        }
    }

    private JsonNode respondWriter(String prompt) {
        var root = objectMapper.createObjectNode();
        var notes = root.putArray("notes");
        for (String line : prompt.split("\n")) {
            Matcher m = WRITER_POINT.matcher(line);
            if (m.matches()) {
                String point = m.group(1).strip();
                var note = notes.addObject();
                note.put("point", point);
                note.put("conclusion", point + "是课程重点掌握的核心原理，在具体条件下保持稳定性质。");
            }
        }
        return root;
    }

    private JsonNode respondQuickRef(String prompt) {
        var root = objectMapper.createObjectNode();
        var picks = root.putArray("picks");
        for (String line : prompt.split("\n")) {
            Matcher m = QUICK_REF_ITEM.matcher(line);
            if (m.matches()) {
                picks.add(Integer.parseInt(m.group(1)));
                if (picks.size() == 15) {
                    break;
                }
            }
        }
        return root;
    }

    private Set<Long> extractLocatorMaterialIds(List<String> locators) throws Exception {
        Set<Long> ids = new LinkedHashSet<>();
        for (String locatorJson : locators) {
            JsonNode node = objectMapper.readTree(locatorJson);
            if (node.has("materialId")) {
                ids.add(node.path("materialId").asLong());
            }
        }
        return ids;
    }

    private static Long extractMaterialId(Wrapper<?> wrapper, Set<Long> knownIds) {
        if (wrapper instanceof AbstractWrapper<?, ?, ?> abstractWrapper) {
            abstractWrapper.getSqlSegment();
            for (Object value : abstractWrapper.getParamNameValuePairs().values()) {
                if (value instanceof Number number) {
                    long candidate = number.longValue();
                    if (knownIds.contains(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }
}
