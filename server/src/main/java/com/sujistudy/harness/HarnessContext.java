package com.sujistudy.harness;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class HarnessContext {

    private final String runId;
    private final List<Long> materialIds;
    private final boolean forceFailBatch;
    private final Map<String, Object> state = new HashMap<>();

    public HarnessContext(String runId, List<Long> materialIds, boolean forceFailBatch) {
        this.runId = runId;
        this.materialIds = materialIds;
        this.forceFailBatch = forceFailBatch;
    }

    public String runId() {
        return runId;
    }

    public List<Long> materialIds() {
        return materialIds;
    }

    public boolean forceFailBatch() {
        return forceFailBatch;
    }

    public Map<String, Object> state() {
        return state;
    }

    public void putState(String key, Object value) {
        state.put(key, value);
    }

    public Object getState(String key) {
        return state.get(key);
    }
}
