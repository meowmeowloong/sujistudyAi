package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.PasswordHasher;
import com.sujistudy.auth.TokenService;
import com.sujistudy.auth.UserContext;
import com.sujistudy.controller.HarnessController;
import com.sujistudy.controller.MockAttemptController;
import com.sujistudy.entity.AssistantMessage;
import com.sujistudy.entity.AssistantSession;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.MockAttempt;
import com.sujistudy.entity.MockAttemptAnswer;
import com.sujistudy.entity.MockPaper;
import com.sujistudy.entity.MockQuestion;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackContrast;
import com.sujistudy.entity.PackContrastEvidence;
import com.sujistudy.entity.PackEmphasis;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.PackQuickRef;
import com.sujistudy.entity.Question;
import com.sujistudy.entity.User;
import com.sujistudy.knowledge.KnowledgeStateService;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmSupport;
import com.sujistudy.mapper.AssistantMessageMapper;
import com.sujistudy.mapper.AssistantSessionMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.MockAttemptAnswerMapper;
import com.sujistudy.mapper.MockAttemptMapper;
import com.sujistudy.mapper.MockPaperMapper;
import com.sujistudy.mapper.MockQuestionMapper;
import com.sujistudy.mapper.PackContrastEvidenceMapper;
import com.sujistudy.mapper.PackContrastMapper;
import com.sujistudy.mapper.PackEmphasisMapper;
import com.sujistudy.mapper.PackEvidenceMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.PackQuickRefMapper;
import com.sujistudy.mapper.QuestionMapper;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.model.MaterialType;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExtractionService.MaterialNotFoundException;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SamplePackServiceTest {

    private static final long USER_ID = 7L;
    private static final String RUN_ID = "sample-7";
    private static final String TITLE = "计算机网络核心考点速成（脱敏示例课）";
    private static final String MOCK_DESCRIPTION = "示例卷：计算机网络核心考点自测卷";
    private static final String CORRECT_SUBJECTIVE_ANSWER =
            "流量控制针对接收方缓存，依赖接收窗口 rwnd 与滑动窗口；拥塞控制针对网络负载，"
                    + "依赖 cwnd 和 ssthresh，慢开始指数增长，达到门限后拥塞避免，3 个重复确认触发快重传。";

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(
                new MybatisConfiguration(), "sample-pack-test");
        for (Class<?> entity : List.of(Material.class, MaterialBlock.class, Question.class, HarnessRun.class,
                Pack.class, PackPoint.class, PackEvidence.class, PackPointQuestion.class, PackEmphasis.class,
                PackQuickRef.class, PackContrast.class, PackContrastEvidence.class, MockPaper.class,
                MockQuestion.class, AssistantSession.class, AssistantMessage.class, MockAttempt.class,
                MockAttemptAnswer.class)) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    @Test
    void loadsSamplePackAndSeedsAllExpectedRowsIdempotently() throws Exception {
        Fixture fx = new Fixture();

        PackService.NoteSummary first = fx.service.ensureSamplePack(USER_ID);

        assertThat(first.runId()).isEqualTo(RUN_ID);
        assertThat(first.title()).isEqualTo(TITLE);
        assertThat(first.pointCount()).isEqualTo(8);

        assertThat(fx.materials).hasSize(3);
        assertThat(fx.materials).extracting(Material::getMaterialType)
                .containsExactly(MaterialType.LECTURE_PDF, MaterialType.PAST_EXAM, MaterialType.QUIZ);
        assertThat(fx.materials).extracting(Material::getTitle)
                .containsExactly("计算机网络高频考点精讲讲义（示例）",
                        "2024 计算机网络期末真题卷（脱敏示例）",
                        "传输层与网络层随堂小测（示例）");
        assertThat(fx.materials).extracting(Material::getObjectKey)
                .containsExactly("sample/lecture-cn.pdf", "sample/past-exam-2024-cn.pdf",
                        "sample/quiz-transport-network.pdf");
        assertThat(fx.materials).extracting(Material::getPageCount).containsExactly(18, 6, 3);
        assertThat(fx.materials).allMatch(material -> "READY".equals(material.getStatus()));
        assertThat(fx.blocks).isNotEmpty();
        assertThat(fx.blocks).anyMatch(block -> "PARAGRAPH".equals(block.getBlockType())
                && Integer.valueOf(1).equals(block.getPageNo()));

        assertThat(fx.questions).hasSize(5);
        assertThat(fx.questions).extracting(Question::getQuestionNo)
                .containsExactly("1", "2", "3", "1", "2");
        assertThat(fx.questions).extracting(Question::getMaterialId)
                .containsExactly(fx.materials.get(1).getId(), fx.materials.get(1).getId(),
                        fx.materials.get(1).getId(), fx.materials.get(2).getId(),
                        fx.materials.get(2).getId());
        assertThat(fx.questions).extracting(Question::getSourceType)
                .containsOnly(MaterialType.PAST_EXAM, MaterialType.QUIZ);

        Pack pack = fx.packRef.get();
        assertThat(pack).isNotNull();
        assertThat(pack.getStatus()).isEqualTo("DONE");
        assertThat(pack.getTitle()).isEqualTo(TITLE);
        assertThat(pack.getStructureJson()).contains("第一章：数据链路层与局域网",
                "第二章：网络层与 IP 路由", "第三章：传输层可靠传输与拥塞控制");
        HarnessRun run = fx.runRef.get();
        assertThat(run).isNotNull();
        assertThat(run.getStatus()).isEqualTo("DONE");
        assertThat(run.getAttempts()).isEqualTo(1);
        assertThat(run.getMaterialIds()).isEqualTo(fx.materials.stream()
                .map(material -> String.valueOf(material.getId())).reduce((a, b) -> a + "," + b).orElseThrow());

        assertThat(fx.points).hasSize(8);
        assertThat(fx.points.stream().map(PackPoint::getSection).distinct().toList())
                .containsExactly("第一章：数据链路层与局域网", "第二章：网络层与 IP 路由",
                        "第三章：传输层可靠传输与拥塞控制");
        assertThat(fx.points).extracting(PackPoint::getExamHeatScore).contains(3.75, 5.0);
        assertThat(fx.points.get(0).getExamYearsJson()).isEqualTo("[\"2024\",\"2023\",\"2022\"]");
        assertThat(fx.points).allMatch(point -> point.getExamPaperHits() != null
                && point.getPastExamHits() != null && point.getTotalQuestionHits() != null
                && point.getExamHeatScore() != null && point.getExamYearsJson() != null);
        assertThat(fx.points).anyMatch(point -> point.getConclusion().contains("$$"));
        assertThat(fx.points).anyMatch(point -> point.getConclusion().contains("$"));

        assertThat(fx.evidences).hasSize(16);
        List<PackEvidence> textEvidences = fx.evidences.stream()
                .filter(evidence -> "TEXT".equals(evidence.getEvType())).toList();
        List<PackEvidence> questionEvidences = fx.evidences.stream()
                .filter(evidence -> "QUESTION".equals(evidence.getEvType())).toList();
        assertThat(textEvidences).hasSize(8);
        assertThat(questionEvidences).hasSize(8);
        assertThat(textEvidences).allMatch(evidence -> evidence.getSnippet() != null
                && evidence.getSnippet().contains("###")
                && evidence.getSnippet().length() <= 1024
                && evidence.getLocatorJson().contains("materialId"));
        assertThat(questionEvidences).allMatch(evidence -> evidence.getLocatorJson().contains("\"materialId\"")
                && evidence.getLocatorJson().contains("\"question\""));
        assertThat(fx.evidences).allMatch(evidence -> "DONE".equals(evidence.getStatus()));

        assertThat(fx.pointQuestions).hasSize(8);
        assertThat(fx.pointQuestions).allSatisfy(link -> {
            assertThat(link.getPackId()).isEqualTo(pack.getId());
            assertThat(link.getPointId()).isNotNull();
            assertThat(link.getMaterialId()).isNotNull();
            assertThat(link.getQuestionId()).isNotNull();
            assertThat(link.getSourceType()).isIn("PAST_EXAM", "QUIZ");
        });

        assertThat(fx.quickRefs).hasSize(4);
        assertThat(fx.quickRefs).allMatch(ref -> "TEXT".equals(ref.getEvType())
                && ref.getLocatorJson() != null && ref.getContent() != null && !ref.getContent().isBlank());

        assertThat(fx.contrasts).hasSize(3);
        assertThat(fx.contrasts).extracting(PackContrast::getTitle)
                .containsExactly("流量控制 vs 拥塞控制", "TCP vs UDP", "虚电路 vs 数据报");
        assertThat(fx.contrastEvidences).hasSize(6);
        assertThat(fx.contrastEvidences).allMatch(evidence -> "TEXT".equals(evidence.getEvType())
                && evidence.getLocatorJson() != null && evidence.getSnippet() != null);
        assertThat(fx.contrastEvidences).extracting(PackContrastEvidence::getSide)
                .containsOnly("L", "R");

        assertThat(fx.emphases).hasSize(4);
        assertThat(fx.emphases).extracting(PackEmphasis::getCategory)
                .containsExactlyInAnyOrder("MUST_TEST", "TRAP", "SCOPE", "HOMEWORK");
        assertThat(fx.emphases).allSatisfy(emphasis -> {
            assertThat(emphasis.getPointId()).isNotNull();
            assertThat(emphasis.getMaterialId()).isEqualTo(fx.materials.get(0).getId());
            assertThat(emphasis.getEndMs()).isGreaterThan(emphasis.getStartMs());
            assertThat(emphasis.getSummary()).isNotBlank();
        });
        assertThat(fx.emphases.get(0).getPointId()).isEqualTo(fx.points.get(7).getId());

        assertThat(fx.papers).hasSize(2);
        MockPaper answer = fx.papers.get(0);
        MockPaper blank = fx.papers.get(1);
        assertThat(answer.getVariant()).isEqualTo("ANSWER");
        assertThat(blank.getVariant()).isEqualTo("BLANK");
        assertThat(answer.getDescription()).isEqualTo(MOCK_DESCRIPTION);
        assertThat(blank.getDescription()).isEqualTo(MOCK_DESCRIPTION);
        assertThat(answer.getId()).isLessThan(blank.getId());
        assertThat(fx.mockQuestions).hasSize(8);
        List<MockQuestion> answerQuestions = fx.mockQuestions.stream()
                .filter(row -> answer.getId().equals(row.getPaperId()))
                .sorted(Comparator.comparingInt(MockQuestion::getQuestionNo)).toList();
        List<MockQuestion> blankQuestions = fx.mockQuestions.stream()
                .filter(row -> blank.getId().equals(row.getPaperId()))
                .sorted(Comparator.comparingInt(MockQuestion::getQuestionNo)).toList();
        assertThat(answerQuestions).hasSize(4);
        assertThat(blankQuestions).hasSize(4);
        for (int index = 0; index < 4; index++) {
            MockQuestion answerQuestion = answerQuestions.get(index);
            MockQuestion blankQuestion = blankQuestions.get(index);
            assertThat(answerQuestion.getQuestionNo()).isEqualTo(index + 1);
            assertThat(blankQuestion.getQuestionNo()).isEqualTo(answerQuestion.getQuestionNo());
            assertThat(blankQuestion.getQuestionType()).isEqualTo(answerQuestion.getQuestionType());
            assertThat(blankQuestion.getStem()).isEqualTo(answerQuestion.getStem());
            assertThat(blankQuestion.getOptionsJson()).isEqualTo(answerQuestion.getOptionsJson());
            assertThat(blankQuestion.getSourceJson()).isEqualTo(answerQuestion.getSourceJson());
            assertThat(answerQuestion.getAnswer()).isNotBlank();
            assertThat(blankQuestion.getAnswer()).isNull();
            assertThat(blankQuestion.getSteps()).isNull();
        }
        assertThat(answerQuestions.get(0).getSourceJson()).contains("\"pointId\"", "\"pointName\"");
        assertThat(answerQuestions.get(0).getOptionsJson()).contains("A. ", "B. ", "C. ", "D. ");
        assertThat(answerQuestions.get(3).getQuestionType()).isEqualTo("简答");
        assertThat(answerQuestions.get(3).getStem()).contains("流量控制", "拥塞控制");

        assertThat(fx.sessions).hasSize(1);
        AssistantSession session = fx.sessions.get(0);
        assertThat(session.getTitle()).isEqualTo("示例答疑：TIME_WAIT 与拥塞控制");
        assertThat(session.getRunId()).isEqualTo(RUN_ID);
        assertThat(session.getUserId()).isEqualTo(USER_ID);
        assertThat(session.getMessageCount()).isEqualTo(4);
        assertThat(fx.messages).hasSize(4);
        assertThat(fx.messages).extracting(AssistantMessage::getRole)
                .containsExactly("user", "assistant", "user", "assistant");
        assertThat(fx.messages.get(0).getCitationsJson()).isNull();
        JsonNode citations = new ObjectMapper().readTree(fx.messages.get(1).getCitationsJson());
        assertThat(citations.isArray()).isTrue();
        assertThat(citations.size()).isEqualTo(1);
        assertThat(citations.get(0).path("pointId").asLong()).isEqualTo(fx.points.get(5).getId());
        assertThat(citations.get(0).path("pointName").asText()).isEqualTo(fx.points.get(5).getPointName());
        assertThat(citations.get(0).path("evidenceId").asLong()).isEqualTo(fx.evidences.get(10).getId());
        assertThat(citations.get(0).path("snippet").asText()).isNotBlank();

        PaperService.QuestionView original = new PaperService.QuestionView(1, "单选", "原题", List.of("A. 选项"),
                "B", "步骤", Map.of("pointName", "CSMA/CD 与争用期"));
        for (int questionNo = 1; questionNo <= 4; questionNo++) {
            var firstVariant = fx.service.sampleVariant(RUN_ID, blank.getId(), questionNo, original, List.of());
            var secondVariant = fx.service.sampleVariant(RUN_ID, blank.getId(), questionNo, original,
                    List.of(firstVariant.stem()));
            assertThat(firstVariant.variantOfQuestionNo()).isEqualTo(questionNo);
            assertThat(firstVariant.source()).isSameAs(original.source());
            assertThat(secondVariant.stem()).isNotBlank().isNotEqualTo(firstVariant.stem());
            assertThat(secondVariant.source()).isSameAs(original.source());
            Set<String> seenStems = new HashSet<>();
            seenStems.add(firstVariant.stem());
            seenStems.add(secondVariant.stem());
            var thirdVariant = fx.service.sampleVariant(RUN_ID, blank.getId(), questionNo, original,
                    List.of(firstVariant.stem(), secondVariant.stem()));
            assertThat(seenStems).contains(thirdVariant.stem());
            assertThat(firstVariant.stem()).isNotBlank();
            assertThat(secondVariant.stem()).isNotBlank();
        }
        assertThatThrownBy(() -> fx.service.sampleVariant(RUN_ID, blank.getId(), 99, original, List.of()))
                .isInstanceOf(MaterialNotFoundException.class);

        PackService.NoteSummary second = fx.service.ensureSamplePack(USER_ID);

        assertThat(second).isEqualTo(first);
        verify(fx.packMapper, times(1)).insert(any(Pack.class));
        verify(fx.harnessRunMapper, times(1)).insert(any(HarnessRun.class));
        verify(fx.materialMapper, times(3)).insert(any(Material.class));
        verify(fx.questionMapper, times(5)).insert(any(Question.class));
        verify(fx.packPointMapper, times(8)).insert(any(PackPoint.class));
        verify(fx.packEvidenceMapper, times(16)).insert(any(PackEvidence.class));
        verify(fx.packPointQuestionMapper, times(8)).insert(any(PackPointQuestion.class));
        verify(fx.packQuickRefMapper, times(4)).insert(any(PackQuickRef.class));
        verify(fx.packContrastMapper, times(3)).insert(any(PackContrast.class));
        verify(fx.packContrastEvidenceMapper, times(6)).insert(any(PackContrastEvidence.class));
        verify(fx.packEmphasisMapper, times(4)).insert(any(PackEmphasis.class));
        verify(fx.mockPaperMapper, times(2)).insert(any(MockPaper.class));
        verify(fx.mockQuestionMapper, times(8)).insert(any(MockQuestion.class));
        verify(fx.assistantSessionMapper, times(1)).insert(any(AssistantSession.class));
        verify(fx.assistantMessageMapper, times(4)).insert(any(AssistantMessage.class));
    }

    @Test
    void rejectsInvalidUserIdsAndGradesSampleSubjectiveByKeywordGroups() {
        Fixture fx = new Fixture();

        assertThatThrownBy(() -> fx.service.ensureSamplePack(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fx.service.ensureSamplePack(0L))
                .isInstanceOf(IllegalArgumentException.class);

        SamplePackService.OfflineGrade correct = fx.service.gradeSampleSubjective(
                RUN_ID, 4, CORRECT_SUBJECTIVE_ANSWER);
        assertThat(correct.correct()).isTrue();
        assertThat(correct.reasoning()).isNotBlank();
        assertThat(correct.reasoning().codePointCount(0, correct.reasoning().length())).isLessThanOrEqualTo(60);

        SamplePackService.OfflineGrade partial = fx.service.gradeSampleSubjective(
                RUN_ID, 4, "流量控制就是拥塞控制");
        assertThat(partial.correct()).isFalse();
        assertThat(partial.reasoning()).isNotBlank();
        assertThat(partial.reasoning().codePointCount(0, partial.reasoning().length())).isLessThanOrEqualTo(60);

        SamplePackService.OfflineGrade blank = fx.service.gradeSampleSubjective(RUN_ID, 4, "  ");
        assertThat(blank.correct()).isFalse();
        assertThat(blank.reasoning()).isEqualTo("未作答");

        assertThatThrownBy(() -> fx.service.gradeSampleSubjective(RUN_ID, 99, CORRECT_SUBJECTIVE_ANSWER))
                .isInstanceOf(MaterialNotFoundException.class);
    }

    @Test
    void sampleAttemptVariantAndLoadFlowsDoNotTouchQuotaModelOrGuard() {
        Fixture fx = new Fixture();
        QuotaService quota = mock(QuotaService.class);
        LlmSupport llm = mock(LlmSupport.class);
        ChatModelFactory models = mock(ChatModelFactory.class);
        OperationGuardService guard = mock(OperationGuardService.class);
        MockAttemptMapper attempts = mock(MockAttemptMapper.class);
        MockAttemptAnswerMapper attemptAnswers = mock(MockAttemptAnswerMapper.class);
        KnowledgeStateService knowledge = mock(KnowledgeStateService.class);
        when(attempts.insert(any(MockAttempt.class))).thenAnswer(invocation -> {
            invocation.<MockAttempt>getArgument(0).setId(9001L);
            return 1;
        });

        PackService.NoteSummary summary = fx.service.ensureSamplePack(USER_ID);
        HarnessRun run = fx.runRef.get();
        MockPaper answerPaper = fx.papers.stream()
                .filter(paper -> "ANSWER".equals(paper.getVariant())).findFirst().orElseThrow();
        MockPaper blankPaper = fx.papers.stream()
                .filter(paper -> "BLANK".equals(paper.getVariant())).findFirst().orElseThrow();
        assertThat(answerPaper.getId()).isLessThan(blankPaper.getId());

        PaperService paperService = new PaperService(fx.packMapper, fx.packPointMapper, fx.packEvidenceMapper,
                fx.harnessRunMapper, fx.questionMapper, fx.mockPaperMapper, fx.mockQuestionMapper, llm);
        paperService.setSamplePackService(fx.service);

        PaperService.VariantQuestionView directVariant = paperService.generateVariant(
                RUN_ID, blankPaper.getId(), 1, List.of());
        assertThat(directVariant.stem()).isNotBlank();

        HarnessOrchestrator orchestrator = mock(HarnessOrchestrator.class);
        when(orchestrator.requireOwnedRun(RUN_ID, USER_ID)).thenReturn(run);
        HarnessController harnessController = new HarnessController(orchestrator, mock(PackService.class),
                paperService, quota, models, mock(RedisLock.class), mock(PaperGenerationJobService.class));
        harnessController.setSamplePackService(fx.service);

        UserContext.set(USER_ID);
        try {
            PackService.NoteSummary loaded = harnessController.loadSamplePack();
            assertThat(loaded).isEqualTo(summary);
            PaperService.VariantQuestionView controllerVariant = harnessController.generateVariant(
                    RUN_ID, blankPaper.getId(), 1, null);
            assertThat(controllerVariant.stem()).isNotBlank();
            assertThat(controllerVariant.source()).isNotNull();
        } finally {
            UserContext.clear();
        }

        MockAttemptService attemptService = new MockAttemptService(orchestrator, paperService, attempts,
                attemptAnswers, llm, knowledge, quota);
        attemptService.setSamplePackService(fx.service);
        MockAttemptController attemptController = new MockAttemptController(attemptService, guard);
        attemptController.setSamplePackService(fx.service);

        UserContext.set(USER_ID);
        try {
            MockAttemptService.Diagnosis diagnosis = attemptController.submit(RUN_ID,
                    new MockAttemptController.AttemptRequest(blankPaper.getId(), List.of(
                            new MockAttemptService.SubmittedAnswer(1, "B"),
                            new MockAttemptService.SubmittedAnswer(2, "C"),
                            new MockAttemptService.SubmittedAnswer(3, "B"),
                            new MockAttemptService.SubmittedAnswer(4, CORRECT_SUBJECTIVE_ANSWER))));
            assertThat(diagnosis.total()).isEqualTo(4);
            assertThat(diagnosis.correct()).isEqualTo(4);
            assertThat(diagnosis.questions()).extracting(MockAttemptService.QuestionDiagnosis::correct)
                    .containsExactly(true, true, true, true);
            assertThat(diagnosis.questions().get(3).reasoning()).isNotBlank();
        } finally {
            UserContext.clear();
        }

        verifyNoInteractions(quota, llm, models, guard);
    }

    @Test
    void desktopOnboardingTriggersSamplePackWhenPresentAndSucceedsWhenNull(@TempDir Path tempDir) {
        UserMapper users = mock(UserMapper.class);
        User desktopUser = new User();
        desktopUser.setId(42L);
        desktopUser.setUsername(DesktopOnboardingService.DESKTOP_USERNAME);
        desktopUser.setRole("ADMIN");
        desktopUser.setStatus("ACTIVE");
        desktopUser.setTokenVersion(1);
        when(users.selectByUsername(DesktopOnboardingService.DESKTOP_USERNAME)).thenReturn(desktopUser);
        SystemSettingsMapper settingsMapper = mock(SystemSettingsMapper.class);
        when(settingsMapper.find()).thenReturn(null);
        PasswordHasher hasher = new PasswordHasher();
        TokenService tokens = new TokenService("sample-test-jwt-secret", 1);
        LlmConfigService llmConfigs = mock(LlmConfigService.class);
        FFmpegInstallerService ffmpegInstaller = mock(FFmpegInstallerService.class);
        AuthConfigService authConfig = new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20);

        SamplePackService samplePackService = mock(SamplePackService.class);
        when(samplePackService.ensureSamplePack(42L))
                .thenReturn(new PackService.NoteSummary(RUN_ID, TITLE, "2026-12-01T10:00:00", 8));
        DesktopOnboardingService withSample = new DesktopOnboardingService(users, hasher, tokens,
                llmConfigs, settingsMapper, authConfig, ffmpegInstaller,
                tempDir.resolve("data-with-sample").toString(), "", "trial-chat", "trial-asr",
                "trial-ocr", "trial-embed");
        withSample.setSamplePackService(samplePackService);

        var completed = withSample.completeOnboarding();

        assertThat(completed.onboardingCompleted()).isTrue();
        verify(samplePackService).ensureSamplePack(42L);

        DesktopOnboardingService withoutSample = new DesktopOnboardingService(users, hasher, tokens,
                llmConfigs, settingsMapper, new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20),
                ffmpegInstaller, tempDir.resolve("data-without-sample").toString(), "",
                "trial-chat", "trial-asr", "trial-ocr", "trial-embed");

        var completedWithout = withoutSample.completeOnboarding();

        assertThat(completedWithout.onboardingCompleted()).isTrue();

        SamplePackService failing = mock(SamplePackService.class);
        when(failing.ensureSamplePack(42L)).thenThrow(new IllegalStateException("seed failed"));
        DesktopOnboardingService withFailure = new DesktopOnboardingService(users, hasher, tokens,
                llmConfigs, settingsMapper, new AuthConfigService("desktop", "open", "jlu.edu.cn", "on", 20),
                ffmpegInstaller, tempDir.resolve("data-with-failure").toString(), "",
                "trial-chat", "trial-asr", "trial-ocr", "trial-embed");
        withFailure.setSamplePackService(failing);

        var completedWithFailure = withFailure.completeOnboarding();

        assertThat(completedWithFailure.onboardingCompleted()).isTrue();
        verify(failing).ensureSamplePack(42L);
    }

    private static Long numericParam(Object wrapper) {
        if (wrapper instanceof LambdaQueryWrapper<?> query) {
            query.getSqlSegment();
            for (Object value : query.getParamNameValuePairs().values()) {
                if (value instanceof Number number) {
                    return number.longValue();
                }
            }
        }
        return null;
    }

    private static final class Fixture {
        final MaterialMapper materialMapper = mock(MaterialMapper.class);
        final MaterialBlockMapper materialBlockMapper = mock(MaterialBlockMapper.class);
        final QuestionMapper questionMapper = mock(QuestionMapper.class);
        final HarnessRunMapper harnessRunMapper = mock(HarnessRunMapper.class);
        final PackMapper packMapper = mock(PackMapper.class);
        final PackPointMapper packPointMapper = mock(PackPointMapper.class);
        final PackEvidenceMapper packEvidenceMapper = mock(PackEvidenceMapper.class);
        final PackPointQuestionMapper packPointQuestionMapper = mock(PackPointQuestionMapper.class);
        final PackEmphasisMapper packEmphasisMapper = mock(PackEmphasisMapper.class);
        final PackQuickRefMapper packQuickRefMapper = mock(PackQuickRefMapper.class);
        final PackContrastMapper packContrastMapper = mock(PackContrastMapper.class);
        final PackContrastEvidenceMapper packContrastEvidenceMapper = mock(PackContrastEvidenceMapper.class);
        final MockPaperMapper mockPaperMapper = mock(MockPaperMapper.class);
        final MockQuestionMapper mockQuestionMapper = mock(MockQuestionMapper.class);
        final AssistantSessionMapper assistantSessionMapper = mock(AssistantSessionMapper.class);
        final AssistantMessageMapper assistantMessageMapper = mock(AssistantMessageMapper.class);

        final List<Material> materials = new ArrayList<>();
        final List<MaterialBlock> blocks = new ArrayList<>();
        final List<Question> questions = new ArrayList<>();
        final List<PackPoint> points = new ArrayList<>();
        final List<PackEvidence> evidences = new ArrayList<>();
        final List<PackPointQuestion> pointQuestions = new ArrayList<>();
        final List<PackEmphasis> emphases = new ArrayList<>();
        final List<PackQuickRef> quickRefs = new ArrayList<>();
        final List<PackContrast> contrasts = new ArrayList<>();
        final List<PackContrastEvidence> contrastEvidences = new ArrayList<>();
        final List<MockPaper> papers = new ArrayList<>();
        final List<MockQuestion> mockQuestions = new ArrayList<>();
        final List<AssistantSession> sessions = new ArrayList<>();
        final List<AssistantMessage> messages = new ArrayList<>();
        final AtomicReference<HarnessRun> runRef = new AtomicReference<>();
        final AtomicReference<Pack> packRef = new AtomicReference<>();
        final AtomicLong ids = new AtomicLong(1000);
        final SamplePackService service;

        Fixture() {
            when(materialMapper.insert(any(Material.class))).thenAnswer(invocation -> {
                Material row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                materials.add(row);
                return 1;
            });
            when(materialMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(materials));
            when(materialMapper.updateById(any(Material.class))).thenReturn(1);
            when(materialBlockMapper.insert(any(MaterialBlock.class))).thenAnswer(invocation -> {
                MaterialBlock row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                blocks.add(row);
                return 1;
            });
            when(materialBlockMapper.selectCount(any())).thenReturn(0L);

            when(questionMapper.insert(any(Question.class))).thenAnswer(invocation -> {
                Question row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                questions.add(row);
                return 1;
            });
            when(questionMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(questions));

            when(harnessRunMapper.insert(any(HarnessRun.class))).thenAnswer(invocation -> {
                HarnessRun row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                runRef.set(row);
                return 1;
            });
            when(harnessRunMapper.updateById(any(HarnessRun.class))).thenReturn(1);
            when(harnessRunMapper.selectOne(any())).thenAnswer(invocation -> runRef.get());

            when(packMapper.insert(any(Pack.class))).thenAnswer(invocation -> {
                Pack row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                packRef.set(row);
                return 1;
            });
            when(packMapper.updateById(any(Pack.class))).thenReturn(1);
            when(packMapper.selectOne(any())).thenAnswer(invocation -> packRef.get());

            when(packPointMapper.insert(any(PackPoint.class))).thenAnswer(invocation -> {
                PackPoint row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                points.add(row);
                return 1;
            });
            when(packPointMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(points));
            when(packPointMapper.selectCount(any())).thenAnswer(invocation -> (long) points.size());

            when(packEvidenceMapper.insert(any(PackEvidence.class))).thenAnswer(invocation -> {
                PackEvidence row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                evidences.add(row);
                return 1;
            });
            when(packEvidenceMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(evidences));

            when(packPointQuestionMapper.insert(any(PackPointQuestion.class))).thenAnswer(invocation -> {
                PackPointQuestion row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                pointQuestions.add(row);
                return 1;
            });
            when(packPointQuestionMapper.selectList(any()))
                    .thenAnswer(invocation -> new ArrayList<>(pointQuestions));

            when(packEmphasisMapper.insert(any(PackEmphasis.class))).thenAnswer(invocation -> {
                PackEmphasis row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                emphases.add(row);
                return 1;
            });

            when(packQuickRefMapper.insert(any(PackQuickRef.class))).thenAnswer(invocation -> {
                PackQuickRef row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                quickRefs.add(row);
                return 1;
            });
            when(packQuickRefMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(quickRefs));

            when(packContrastMapper.insert(any(PackContrast.class))).thenAnswer(invocation -> {
                PackContrast row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                contrasts.add(row);
                return 1;
            });
            when(packContrastMapper.selectList(any())).thenAnswer(invocation -> new ArrayList<>(contrasts));

            when(packContrastEvidenceMapper.insert(any(PackContrastEvidence.class))).thenAnswer(invocation -> {
                PackContrastEvidence row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                contrastEvidences.add(row);
                return 1;
            });
            when(packContrastEvidenceMapper.selectList(any()))
                    .thenAnswer(invocation -> new ArrayList<>(contrastEvidences));

            when(mockPaperMapper.insert(any(MockPaper.class))).thenAnswer(invocation -> {
                MockPaper row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                papers.add(row);
                return 1;
            });
            when(mockPaperMapper.selectById(any())).thenAnswer(invocation -> {
                Object id = invocation.getArgument(0);
                return papers.stream().filter(paper -> paper.getId() != null && paper.getId().equals(id))
                        .findFirst().orElse(null);
            });
            when(mockPaperMapper.selectList(any())).thenAnswer(invocation -> {
                Long upper = numericParam(invocation.getArgument(0));
                if (upper == null) {
                    return new ArrayList<>(papers);
                }
                return papers.stream().filter(paper -> paper.getId() != null && paper.getId() < upper).toList();
            });

            when(mockQuestionMapper.insert(any(MockQuestion.class))).thenAnswer(invocation -> {
                MockQuestion row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                mockQuestions.add(row);
                return 1;
            });
            when(mockQuestionMapper.selectList(any())).thenAnswer(invocation -> {
                Long paperId = numericParam(invocation.getArgument(0));
                if (paperId == null) {
                    return new ArrayList<>(mockQuestions);
                }
                return mockQuestions.stream().filter(row -> paperId.equals(row.getPaperId())).toList();
            });

            when(assistantSessionMapper.insert(any(AssistantSession.class))).thenAnswer(invocation -> {
                AssistantSession row = invocation.getArgument(0);
                sessions.add(row);
                return 1;
            });
            when(assistantSessionMapper.selectById(any())).thenAnswer(invocation -> {
                Object id = invocation.getArgument(0);
                return sessions.stream().filter(row -> row.getId() != null && row.getId().equals(id))
                        .findFirst().orElse(null);
            });
            when(assistantSessionMapper.updateById(any(AssistantSession.class))).thenReturn(1);
            when(assistantMessageMapper.insert(any(AssistantMessage.class))).thenAnswer(invocation -> {
                AssistantMessage row = invocation.getArgument(0);
                row.setId(ids.incrementAndGet());
                messages.add(row);
                return 1;
            });

            service = new SamplePackService(materialMapper, materialBlockMapper, questionMapper, harnessRunMapper,
                    packMapper, packPointMapper, packEvidenceMapper, packPointQuestionMapper, packEmphasisMapper,
                    packQuickRefMapper, packContrastMapper, packContrastEvidenceMapper, mockPaperMapper,
                    mockQuestionMapper);
            service.setAssistantSessionMapper(assistantSessionMapper);
            service.setAssistantMessageMapper(assistantMessageMapper);
        }
    }
}
