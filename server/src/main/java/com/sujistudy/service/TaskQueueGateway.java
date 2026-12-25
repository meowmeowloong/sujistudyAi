package com.sujistudy.service;

import com.sujistudy.harness.RunMessage;

public interface TaskQueueGateway {

    void enqueuePreprocess(Long materialId);

    void enqueueHarness(RunMessage message);

    static TaskQueueGateway preprocessOnly(PreprocessProducer producer) {
        return new TaskQueueGateway() {
            @Override
            public void enqueuePreprocess(Long materialId) {
                producer.publish(new PreprocessMessage(materialId));
            }

            @Override
            public void enqueueHarness(RunMessage message) {
                throw new UnsupportedOperationException("当前网关仅支持材料预处理任务");
            }
        };
    }

    static TaskQueueGateway harnessOnly(HarnessProducer producer) {
        return new TaskQueueGateway() {
            @Override
            public void enqueuePreprocess(Long materialId) {
                throw new UnsupportedOperationException("当前网关仅支持编排任务");
            }

            @Override
            public void enqueueHarness(RunMessage message) {
                producer.publish(message);
            }
        };
    }
}
