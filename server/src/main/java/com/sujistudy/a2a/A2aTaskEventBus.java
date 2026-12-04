package com.sujistudy.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

@Component
public class A2aTaskEventBus {
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Subscriber>> subscribers = new ConcurrentHashMap<>();
    private final Object[] locks = IntStream.range(0, 64).mapToObj(index -> new Object()).toArray();

    // A snapshot and subscriber registration must not straddle a state transition.
    Object lock(String taskId) {
        return locks[Math.floorMod(taskId.hashCode(), locks.length)];
    }

    public void register(String taskId, Subscriber subscriber) {
        subscribers.compute(taskId, (key, current) -> {
            CopyOnWriteArrayList<Subscriber> list = current == null ? new CopyOnWriteArrayList<>() : current;
            list.add(subscriber);
            return list;
        });
        subscriber.emitter().onCompletion(() -> unregister(taskId, subscriber));
        subscriber.emitter().onTimeout(() -> unregister(taskId, subscriber));
        subscriber.emitter().onError(error -> unregister(taskId, subscriber));
    }

    public void unregister(String taskId, Subscriber subscriber) {
        subscribers.computeIfPresent(taskId, (key, list) -> {
            list.remove(subscriber);
            return list.isEmpty() ? null : list;
        });
    }

    public void publishStatus(String taskId, Object event) {
        publishTask(taskId, event);
    }

    public void publishArtifact(String taskId, Object event) {
        publishTask(taskId, event);
    }

    public void publishTask(String taskId, Object task) {
        var list = subscribers.get(taskId);
        if (list != null) {
            for (Subscriber subscriber : list) {
                if (!send(subscriber, task)) {
                    unregister(taskId, subscriber);
                }
            }
        }
    }

    public void complete(String taskId) {
        var list = subscribers.remove(taskId);
        if (list != null) {
            for (Subscriber subscriber : list) {
                subscriber.emitter().complete();
            }
        }
    }

    boolean send(Subscriber subscriber, Object result) {
        try {
            String json = A2aTaskViews.JSON.writeValueAsString(JsonRpcResponse.success(subscriber.jsonRpcId(), result));
            subscriber.emitter().send(SseEmitter.event().data(json));
            return true;
        } catch (IOException | RuntimeException exception) {
            return false;
        }
    }

    public record Subscriber(SseEmitter emitter, JsonNode jsonRpcId) {
    }
}
