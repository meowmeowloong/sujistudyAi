package com.sujistudy.a2a;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.sujistudy.entity.A2aTask;
import com.sujistudy.mapper.A2aTaskMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.PackMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.sujistudy.a2a.A2aTaskViews.*;

@Service
public class A2aTaskService {
    private final A2aTaskMapper mapper;
    private final MaterialMapper materials;
    private final PackMapper packs;
    private final A2aTaskWorker worker;
    private final A2aTaskEventBus events;
    private final A2aTaskStore store;
    private final A2aTaskViews views;

    public A2aTaskService(A2aTaskMapper mapper, MaterialMapper materials, PackMapper packs, A2aTaskWorker worker,
                          A2aTaskEventBus events, A2aTaskStore store, A2aTaskViews views) {
        this.mapper = mapper;
        this.materials = materials;
        this.packs = packs;
        this.worker = worker;
        this.events = events;
        this.store = store;
        this.views = views;
    }

    public TaskView submit(JsonNode messageNode, String skill) {
        A2aTask task = createTask(messageNode, skill);
        worker.start(task.getTaskId());
        return taskView(task, false, null);
    }

    void submitStreaming(JsonNode message, String skill, SseEmitter emitter, JsonNode jsonRpcId) {
        A2aTask task = createTask(message, skill);
        String taskId = task.getTaskId();
        try {
            subscribe(taskId, emitter, jsonRpcId);
        } finally {
            worker.start(taskId);
        }
    }

    private A2aTask createTask(JsonNode message, String skill) {
        A2aMessages.ParsedMessage parsed = A2aMessages.parse(message, skill, materials, packs);
        String contextId = message.path("contextId").asText("");
        LocalDateTime now = now();

        A2aTask task = new A2aTask();
        task.setTaskId(UUID.randomUUID().toString());
        task.setContextId(contextId.isBlank() ? UUID.randomUUID().toString() : contextId);
        task.setSkill(parsed.skill());
        task.setState(SUBMITTED);
        task.setRequestJson(parsed.messageJson().toString());
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        mapper.insert(task);
        return task;
    }

    public TaskView get(String taskId, Integer historyLength) {
        return taskView(store.get(taskId), true, historyLength);
    }

    public ListTasksResult list(String contextId, String state, int pageSize, String pageToken, boolean includeArtifacts) {
        if (pageSize <= 0 || pageSize > 100) {
            throw A2aException.invalidParams("pageSize", "必须在 1 至 100 之间");
        }
        long offset = pageOffset(pageToken, pageSize);
        List<A2aTask> rows = mapper.selectList(Wrappers.<A2aTask>lambdaQuery()
                .eq(contextId != null, A2aTask::getContextId, contextId)
                .eq(state != null, A2aTask::getState, state)
                .orderByDesc(A2aTask::getUpdatedAt, A2aTask::getId)
                .last("LIMIT " + (pageSize + 1) + " OFFSET " + offset));
        List<TaskView> tasks = rows.stream().limit(pageSize).map(row -> taskView(row, includeArtifacts, null)).toList();
        return new ListTasksResult(tasks, rows.size() > pageSize ? Long.toString(offset + pageSize) : "");
    }

    private static long pageOffset(String token, int pageSize) {
        if (token == null || token.isEmpty()) {
            return 0;
        }
        try {
            if (token.matches("[0-9]+")) {
                long offset = Long.parseLong(token);
                if (offset <= Long.MAX_VALUE - pageSize) {
                    return offset;
                }
            }
        } catch (NumberFormatException ignored) {
            // A numeric token can still exceed the representable offset.
        }
        throw A2aException.invalidParams("pageToken", "必须为有效的十进制偏移量");
    }

    public TaskView cancel(String taskId) {
        synchronized (events.lock(taskId)) {
            A2aTask task = store.get(taskId);
            if (CANCELED.equals(task.getState())) {
                return taskView(task, false, null);
            }
            if (!SUBMITTED.equals(task.getState())) {
                throw A2aException.taskNotCancelable(taskId);
            }
            if (store.transition(task, CANCELED, null)) {
                events.publishStatus(taskId, statusEvent(task, null, null));
                events.complete(taskId);
            } else {
                task = store.get(taskId);
                if (!CANCELED.equals(task.getState())) {
                    throw A2aException.taskNotCancelable(taskId);
                }
            }
            return taskView(task, false, null);
        }
    }

    public void subscribe(String taskId, SseEmitter emitter, JsonNode jsonRpcId) {
        synchronized (events.lock(taskId)) {
            A2aTask task = store.get(taskId);
            if (isTerminal(task.getState())) {
                throw A2aException.unsupportedOperation("任务已结束，无法订阅");
            }
            TaskView snapshot = taskView(task, true, null);
            var subscriber = new A2aTaskEventBus.Subscriber(emitter, jsonRpcId);
            if (!events.send(subscriber, snapshot)) {
                emitter.complete();
                return;
            }
            events.register(taskId, subscriber);
        }
    }

    public TaskView taskView(A2aTask task, boolean includeArtifacts, Integer historyLength) {
        return views.taskView(task, includeArtifacts, historyLength);
    }

    public record ListTasksResult(List<TaskView> tasks, String nextPageToken) {
    }
}
