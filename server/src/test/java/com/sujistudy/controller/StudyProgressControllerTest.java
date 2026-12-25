package com.sujistudy.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.HarnessRun;
import com.sujistudy.entity.Pack;
import com.sujistudy.llm.ChatModelFactory;
import com.sujistudy.mapper.AgentRunMapper;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.redis.RedisLock;
import com.sujistudy.service.ExamFrequencyService;
import com.sujistudy.service.HarnessOrchestrator;
import com.sujistudy.service.HarnessProducer;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperGenerationJobService;
import com.sujistudy.service.PaperService;
import com.sujistudy.service.QuotaService;
import com.sujistudy.service.StudyProgressService;
import com.sujistudy.service.StudyProgressService.PointMasteryResult;
import com.sujistudy.service.StudyProgressService.StudyProgressView;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StudyProgressControllerTest {

    private static final long USER_ID = 7L;
    private static final String BASE = "/api/harness/runs";

    private final HarnessRunMapper runs = mock(HarnessRunMapper.class);
    private final PackService packs = mock(PackService.class);
    private final StudyProgressService progress = mock(StudyProgressService.class);
    private HarnessOrchestrator orchestrator;
    private HarnessController controller;
    private MockMvc mvc;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "progress-test"),
                HarnessRun.class);
    }

    @BeforeEach
    void setUp() {
        UserContext.set(USER_ID);
        orchestrator = new HarnessOrchestrator(runs, mock(AgentRunMapper.class), List.of(),
                mock(HarnessProducer.class), packs, mock(MaterialService.class), mock(QuotaService.class),
                TransactionOperations.withoutTransaction());
        controller = new HarnessController(orchestrator, packs, mock(PaperService.class), mock(QuotaService.class),
                mock(ChatModelFactory.class), mock(RedisLock.class), mock(PaperGenerationJobService.class),
                mock(MaterialService.class), mock(ExamFrequencyService.class));
        controller.setStudyProgressService(progress);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void returnsProgressForOwnedRun() throws Exception {
        givenRunOwnedBy(USER_ID);
        when(progress.getProgress("run-1", USER_ID))
                .thenReturn(new StudyProgressView("run-1", List.of(200L, 201L)));

        mvc.perform(get(BASE + "/RUN-1/progress"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value("run-1"))
                .andExpect(jsonPath("$.masteredPointIds[0]").value(200))
                .andExpect(jsonPath("$.masteredPointIds[1]").value(201));
        verify(progress).getProgress("run-1", USER_ID);
    }

    @Test
    void returnsEmptyProgressWhenServiceIsUnavailable() throws Exception {
        givenRunOwnedBy(USER_ID);
        controller.setStudyProgressService(null);

        mvc.perform(get(BASE + "/run-1/progress"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value("run-1"))
                .andExpect(jsonPath("$.masteredPointIds").isEmpty());
    }

    @Test
    void updatesPointMasteryForOwnedRun() throws Exception {
        givenRunOwnedBy(USER_ID);
        when(progress.setPointMastery("run-1", 200L, USER_ID, true))
                .thenReturn(new PointMasteryResult("run-1", 200L, true, List.of(200L)));

        mvc.perform(put(BASE + "/RUN-1/points/200/mastery")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mastered\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value("run-1"))
                .andExpect(jsonPath("$.pointId").value(200))
                .andExpect(jsonPath("$.mastered").value(true))
                .andExpect(jsonPath("$.masteredPointIds[0]").value(200));
        verify(progress).setPointMastery("run-1", 200L, USER_ID, true);
    }

    @Test
    void rejectsMissingMasteredFlag() throws Exception {
        givenRunOwnedBy(USER_ID);

        mvc.perform(put(BASE + "/run-1/points/200/mastery")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请指定掌握状态"));
        mvc.perform(put(BASE + "/run-1/points/200/mastery")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请指定掌握状态"));
        verifyNoInteractions(progress);
    }

    @Test
    void rejectsAnotherUsersRunForProgressAndMastery() throws Exception {
        givenRunOwnedBy(8L);

        mvc.perform(get(BASE + "/run-1/progress"))
                .andExpect(status().isNotFound());
        mvc.perform(put(BASE + "/run-1/points/200/mastery")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mastered\":true}"))
                .andExpect(status().isNotFound());
        verifyNoInteractions(progress);
    }

    @Test
    void returnsUserScopedMasteredPointIdsForPack() throws Exception {
        givenRunOwnedBy(USER_ID);
        Pack pack = new Pack();
        pack.setRunId("run-1");
        PackService.PackView view = new PackService.PackView(pack, List.of(), List.of(), List.of(), List.of())
                .withMasteredPointIds(List.of(200L, 201L));
        when(packs.getPack("run-1", USER_ID)).thenReturn(view);

        mvc.perform(get(BASE + "/RUN-1/pack"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pack.runId").value("run-1"))
                .andExpect(jsonPath("$.masteredPointIds[0]").value(200))
                .andExpect(jsonPath("$.masteredPointIds[1]").value(201));
        verify(packs).getPack("run-1", USER_ID);
    }

    private void givenRunOwnedBy(long userId) {
        HarnessRun run = new HarnessRun();
        run.setRunId("run-1");
        run.setUserId(userId);
        run.setStatus("DONE");
        when(runs.selectOne(any())).thenReturn(run);
    }
}
