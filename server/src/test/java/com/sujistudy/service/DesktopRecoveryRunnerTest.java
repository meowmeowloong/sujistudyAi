package com.sujistudy.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.HarnessRunMapper;
import com.sujistudy.mapper.MaterialMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DesktopRecoveryRunnerTest {

    @BeforeAll
    static void initLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Material.class);
    }

    @Test
    void recoverMarksInterruptedAndUnfinishedLocalVideosFailedAndRequeuesFreshProcessing() {
        MaterialMapper materialMapper = mock(MaterialMapper.class);
        HarnessRunMapper harnessRunMapper = mock(HarnessRunMapper.class);
        TaskQueueGateway taskQueueGateway = mock(TaskQueueGateway.class);
        MaterialPreprocessService preprocessService = mock(MaterialPreprocessService.class);
        QuotaService quotaService = mock(QuotaService.class);
        when(preprocessService.maxAttempts()).thenReturn(1);

        Material interrupted = new Material();
        interrupted.setId(1L);
        interrupted.setPreprocessAttempt(1);
        Material queued = new Material();
        queued.setId(2L);
        queued.setPreprocessAttempt(0);
        Material unfinished = new Material();
        unfinished.setId(3L);
        when(materialMapper.selectList(any())).thenReturn(List.of(interrupted, queued), List.of(unfinished));
        when(harnessRunMapper.selectList(any())).thenReturn(List.of());

        var runner = new DesktopRecoveryRunner(materialMapper, harnessRunMapper, taskQueueGateway,
                preprocessService, quotaService);

        int recovered = runner.recover();

        assertEquals(1, recovered);
        verify(taskQueueGateway).enqueuePreprocess(2L);
        verify(taskQueueGateway, never()).enqueuePreprocess(1L);
        verify(taskQueueGateway, never()).enqueuePreprocess(3L);
        ArgumentCaptor<Wrapper<Material>> updates = ArgumentCaptor.forClass(Wrapper.class);
        verify(materialMapper, times(2)).update(isNull(), updates.capture());
        List<Object> values = updates.getAllValues().stream()
                .flatMap(wrapper -> ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs().values().stream())
                .toList();
        assertTrue(values.contains("FAILED"));
        assertTrue(values.contains("上次预处理中断，请重试"));
        assertTrue(values.contains("上次预处理未完成，请重试"));
    }
}
