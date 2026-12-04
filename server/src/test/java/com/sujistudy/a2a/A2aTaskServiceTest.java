package com.sujistudy.a2a;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.sujistudy.entity.A2aTask;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.mapper.A2aTaskMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static com.sujistudy.a2a.A2aTaskViews.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class A2aTaskServiceTest {
    private final A2aTaskMapper mapper = mock(A2aTaskMapper.class);
    private final MaterialMapper materials = mock(MaterialMapper.class);
    private final PackMapper packs = mock(PackMapper.class);
    private final A2aTaskWorker worker = mock(A2aTaskWorker.class);
    private final PackService packService = mock(PackService.class);
    private final PaperService paperService = mock(PaperService.class);
    private final A2aTaskService service = new A2aTaskService(mapper, materials, packs, worker, new A2aTaskEventBus(),
            new A2aTaskStore(mapper), new A2aTaskViews(packService, paperService));

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), A2aTask.class);
    }

    @Test
    void rejectsExamPrepWithoutMaterialIds() {
        assertMissingSkillInput("exam-prep-pack", "materialIds");
    }

    @Test
    void rejectsMockPaperWithoutRunId() {
        assertMissingSkillInput("mock-paper", "runId");
    }

    @Test
    void cancelsSubmittedTaskAndReturnsCanceledOnRetry() {
        A2aTask task = task(SUBMITTED);
        when(mapper.selectOne(any())).thenReturn(task);
        when(mapper.update(isNull(), org.mockito.ArgumentMatchers.<Wrapper<A2aTask>>any())).thenReturn(1);

        assertEquals(CANCELED, service.cancel("task-1").status().state());
        assertNotNull(task.getFinishedAt());
        assertEquals(CANCELED, service.cancel("task-1").status().state());
    }

    @Test
    void workingTaskCannotBeCanceled() {
        when(mapper.selectOne(any())).thenReturn(task(WORKING));
        A2aException exception = assertThrows(A2aException.class, () -> service.cancel("task-1"));
        assertEquals(-32002, exception.getCode());
    }

    @Test
    void submitReturnsSubmittedSnapshotAndStartsWorker() {
        when(packs.selectOne(any())).thenReturn(new Pack());
        JsonNode message = readJson("""
                {"role":"ROLE_USER","parts":[{"text":"生成模拟卷"}],"metadata":{"skill":"mock-paper","runId":"run-1"}}
                """);

        TaskView view = service.submit(message, "mock-paper");

        assertEquals(SUBMITTED, view.status().state());
        assertNull(view.artifacts());
        assertNull(view.history());
        verify(worker).start(view.id());
    }

    @Test
    void buildsCompletedArtifactsAndOptionalHistory() {
        A2aTask task = task(COMPLETED);
        Pack pack = new Pack();
        pack.setStructureJson("[{\"section\":\"HTTP\",\"points\":[\"缓存\"]}]");
        PackPoint point = new PackPoint();
        point.setPointName("缓存");
        PackEvidence evidence = new PackEvidence();
        evidence.setSnippet("Cache-Control");
        when(packService.getPack("run-1")).thenReturn(new PackService.PackView(pack,
                List.of(new PackService.PackPointView(point, List.of(evidence))), List.of(), List.of(), List.of()));
        when(paperService.latest("run-1")).thenReturn(new PaperService.PaperPair(
                new PaperService.PaperView(1L, "HTTP", "ANSWER", List.of()),
                new PaperService.PaperView(2L, "HTTP", "BLANK", List.of())));

        TaskView view = service.taskView(task, true, 1);
        assertEquals(List.of("notes", "cheatsheet", "pitfalls", "mock-paper"),
                view.artifacts().stream().map(TaskView.Artifact::artifactId).toList());
        assertEquals("复习笔记", view.artifacts().get(0).name());
        assertEquals("复习笔记速查条目", view.artifacts().get(1).description());
        TaskView.DataPart notes = view.artifacts().get(0).parts().get(0);
        assertEquals("application/json", notes.mediaType());
        assertEquals("HTTP", notes.data().at("/structure/0/section").asText());
        assertEquals("缓存", notes.data().at("/points/0/pointName").asText());
        assertEquals("Cache-Control", notes.data().at("/points/0/evidences/0/snippet").asText());
        JsonNode paper = view.artifacts().get(3).parts().get(0).data();
        assertEquals("ANSWER", paper.at("/answer/variant").asText());
        assertEquals("BLANK", paper.at("/blank/variant").asText());
        assertEquals("ROLE_USER", view.history().get(0).path("role").asText());
        assertEquals("2026-11-27T01:02:03.004Z", view.status().timestamp());
        assertNull(service.taskView(task, false, 0).history());
        assertNull(service.taskView(task, false, null).artifacts());
    }

    private void assertMissingSkillInput(String skill, String field) {
        JsonNode message = readJson("""
                {"role":"ROLE_USER","parts":[{"text":"test"}],"metadata":{"skill":"%s"}}
                """.formatted(skill));
        A2aException exception = assertThrows(A2aException.class, () -> service.submit(message, skill));
        assertEquals(-32602, exception.getCode());
        assertEquals("message.metadata." + field,
                JSON.valueToTree(exception.getDetails()).at("/0/fieldViolations/0/field").asText());
        verifyNoInteractions(mapper, materials, packs, worker);
    }

    private static A2aTask task(String state) {
        A2aTask task = new A2aTask();
        task.setTaskId("task-1");
        task.setContextId("context-1");
        task.setRunId("run-1");
        task.setSkill("exam-prep-pack");
        task.setState(state);
        task.setUpdatedAt(LocalDateTime.parse("2026-11-27T01:02:03.004"));
        task.setRequestJson("{\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"test\"}]}");
        return task;
    }
}
