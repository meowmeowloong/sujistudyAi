package com.sujistudy.a2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sujistudy.entity.A2aTask;
import com.sujistudy.entity.PackEvidence;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.service.PackService;
import com.sujistudy.service.PaperService;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sujistudy.a2a.TaskView.*;

@Component
class A2aTaskViews {
    static final String SUBMITTED = "TASK_STATE_SUBMITTED";
    static final String WORKING = "TASK_STATE_WORKING";
    static final String COMPLETED = "TASK_STATE_COMPLETED";
    static final String FAILED = "TASK_STATE_FAILED";
    static final String CANCELED = "TASK_STATE_CANCELED";
    static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");

    private final PackService packService;
    private final PaperService paperService;

    A2aTaskViews(PackService packService, PaperService paperService) {
        this.packService = packService;
        this.paperService = paperService;
    }

    static boolean isTerminal(String state) {
        return COMPLETED.equals(state) || FAILED.equals(state) || CANCELED.equals(state);
    }

    static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    TaskView taskView(A2aTask task, boolean includeArtifacts, Integer historyLength) {
        List<Artifact> artifacts = includeArtifacts && COMPLETED.equals(task.getState()) ? artifacts(task, null) : null;
        List<JsonNode> history = historyLength != null && historyLength > 0
                ? List.of(readJson(task.getRequestJson())) : null;
        return new TaskView(task.getTaskId(), task.getContextId(), status(task, task.getErrorMessage()), artifacts, history);
    }

    static StatusEvent statusEvent(A2aTask task, String text, Map<String, Object> metadata) {
        return new StatusEvent(task.getTaskId(), task.getContextId(), status(task, text), metadata);
    }

    private static Status status(A2aTask task, String text) {
        AgentMessage message = text == null ? null : new AgentMessage(UUID.randomUUID().toString(), "ROLE_AGENT",
                task.getTaskId(), task.getContextId(), List.of(new TextPart(text, "text/plain")));
        return new Status(task.getState(), task.getUpdatedAt().format(TIMESTAMP), message);
    }

    static ArtifactEvent artifactEvent(A2aTask task, Artifact artifact) {
        return new ArtifactEvent(task.getTaskId(), task.getContextId(), artifact, false, true);
    }

    List<Artifact> artifacts(A2aTask task, PaperService.PaperPair generated) {
        List<Artifact> artifacts = new ArrayList<>();
        if (A2aMessages.EXAM_PREP_PACK.equals(task.getSkill())) {
            PackService.PackView pack = packService.getPack(task.getRunId());
            var notes = JSON.createObjectNode();
            notes.set("structure", readJson(pack.pack().getStructureJson()));
            notes.set("points", JSON.valueToTree(pack.points().stream().map(A2aTaskViews::point).toList()));
            artifacts.add(artifact("notes", "复习笔记", "知识结构、考点与证据", notes));
            artifacts.add(artifact("cheatsheet", "速查表", "复习笔记速查条目",
                    JSON.valueToTree(Map.of("quickRefs", pack.quickRefs()))));
            artifacts.add(artifact("pitfalls", "易错辨析", "易混概念与各自出处",
                    JSON.valueToTree(Map.of("contrasts", pack.contrasts()))));
        }
        PaperService.PaperPair paper = generated == null ? paperService.latest(task.getRunId()) : generated;
        artifacts.add(artifact("mock-paper", "模拟卷", "附答案版与留白版", JSON.valueToTree(paper)));
        return List.copyOf(artifacts);
    }

    private static JsonNode point(PackService.PackPointView view) {
        PackPoint point = view.point();
        var json = JSON.createObjectNode().put("section", point.getSection()).put("pointName", point.getPointName())
                .put("conclusion", point.getConclusion()).put("status", point.getStatus());
        var evidences = json.putArray("evidences");
        for (PackEvidence evidence : view.evidences()) {
            evidences.addObject().put("evType", evidence.getEvType()).put("locatorJson", evidence.getLocatorJson())
                    .put("snippet", evidence.getSnippet()).put("status", evidence.getStatus())
                    .put("reason", evidence.getReason());
        }
        return json;
    }

    private static Artifact artifact(String id, String name, String description, JsonNode data) {
        return new Artifact(id, name, description, List.of(new DataPart(data, "application/json")));
    }

    static JsonNode readJson(String json) {
        try {
            return json == null ? JSON.nullNode() : JSON.readTree(json);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("任务数据不是有效 JSON", exception);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record StatusEvent(String taskId, String contextId, Status status, Map<String, Object> metadata) {
    }

    record ArtifactEvent(String taskId, String contextId, Artifact artifact, boolean append, boolean lastChunk) {
    }
}
