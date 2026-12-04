package com.sujistudy.a2a;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.entity.A2aTask;
import com.sujistudy.mapper.A2aTaskMapper;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

import static com.sujistudy.a2a.A2aTaskViews.*;

@Component
class A2aTaskStore {
    private final A2aTaskMapper mapper;

    A2aTaskStore(A2aTaskMapper mapper) {
        this.mapper = mapper;
    }

    A2aTask get(String taskId) {
        A2aTask task = mapper.selectOne(Wrappers.<A2aTask>lambdaQuery().eq(A2aTask::getTaskId, taskId));
        if (task == null) {
            throw A2aException.taskNotFound(taskId);
        }
        return task;
    }

    boolean transition(A2aTask task, String state, String error) {
        LocalDateTime updatedAt = now();
        LocalDateTime finishedAt = isTerminal(state) ? updatedAt : null;
        int changed = mapper.update(null, Wrappers.<A2aTask>lambdaUpdate()
                .eq(A2aTask::getTaskId, task.getTaskId()).eq(A2aTask::getState, task.getState())
                .set(A2aTask::getState, state).set(A2aTask::getUpdatedAt, updatedAt)
                .set(A2aTask::getFinishedAt, finishedAt).set(A2aTask::getErrorMessage, error));
        if (changed == 0 && (!state.equals(task.getState()) || !state.equals(get(task.getTaskId()).getState()))) {
            return false;
        }
        task.setState(state);
        task.setUpdatedAt(updatedAt);
        task.setFinishedAt(finishedAt);
        task.setErrorMessage(error);
        return true;
    }

    boolean setRunId(A2aTask task, String runId) {
        int changed = mapper.update(null, Wrappers.<A2aTask>lambdaUpdate()
                .eq(A2aTask::getTaskId, task.getTaskId()).eq(A2aTask::getState, SUBMITTED)
                .set(A2aTask::getRunId, runId));
        task.setRunId(runId);
        return changed > 0;
    }
}
