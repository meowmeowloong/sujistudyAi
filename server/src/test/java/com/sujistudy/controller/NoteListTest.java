package com.sujistudy.controller;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.sujistudy.auth.UserContext;
import com.sujistudy.entity.Pack;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.service.PackService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class NoteListTest {

    private static final String PATH = "/api/harness/runs";

    @Mock private PackMapper packs;
    @Mock private PackPointMapper points;
    @InjectMocks private PackService service;

    private final MybatisConfiguration configuration = new MybatisConfiguration();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        configuration.addMapper(PackMapper.class);
        configuration.addMapper(PackPointMapper.class);
        mvc = MockMvcBuilders.standaloneSetup(new HarnessController(null, service, null, null, null, null, null))
                .build();
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @Test
    void listsOnlyOwnedPacksNewestFirstUpToFiftyWithActualPointCounts() throws Exception {
        UserContext.set(7L);
        when(packs.selectList(any())).thenAnswer(call -> {
            assertQuery(PackMapper.class, "selectList", call.getArgument(0), """
                    SELECT id, run_id, title, created_at FROM pack
                    WHERE (run_id IN (SELECT run_id FROM harness_run WHERE user_id = ?))
                    ORDER BY created_at DESC, id DESC LIMIT 50
                    """, 7L);
            return List.of(
                    pack(12L, "run-new", "复习笔记 A", "2026-12-05T21:04:11"),
                    pack(26L, "run-old", "复习笔记 B", "2026-12-04T08:12:00"));
        });
        when(points.selectMaps(any())).thenAnswer(call -> {
            assertQuery(PackPointMapper.class, "selectMaps", call.getArgument(0), """
                    SELECT pack_id, COUNT(*) AS point_count FROM pack_point
                    WHERE (pack_id IN (?, ?)) GROUP BY pack_id
                    """, 12L, 26L);
            return List.of(Map.of("pack_id", 12L, "point_count", 3L));
        });

        mvc.perform(get(PATH).param("userId", "99"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        [
                          {"runId":"run-new","title":"复习笔记 A","updatedAt":"2026-12-05T21:04:11","pointCount":3},
                          {"runId":"run-old","title":"复习笔记 B","updatedAt":"2026-12-04T08:12:00","pointCount":0}
                        ]
                        """, true));

        verify(packs).selectList(any());
        verify(points).selectMaps(any());
        verifyNoMoreInteractions(packs, points);
    }

    @Test
    void returnsEmptyArrayWithoutQueryingPointsWhenNoPackExists() throws Exception {
        UserContext.set(7L);
        when(packs.selectList(any())).thenReturn(List.of());

        mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(content().json("[]", true));

        verifyNoInteractions(points);
    }

    @Test
    void requiresUserContextBeforeReadingPacks() throws Exception {
        mvc.perform(get(PATH).param("userId", "7"))
                .andExpect(status().isInternalServerError());

        verifyNoInteractions(packs, points);
    }

    private void assertQuery(Class<?> mapper, String statement, Wrapper<?> wrapper, String sql, Object... parameters) {
        var bound = configuration.getMappedStatement(mapper.getName() + "." + statement)
                .getBoundSql(Map.of(Constants.WRAPPER, wrapper));
        var bindings = configuration.newMetaObject(bound.getParameterObject());
        assertThat(normalizeSql(bound.getSql())).isEqualTo(normalizeSql(sql));
        assertThat(bound.getParameterMappings())
                .extracting(mapping -> bindings.getValue(mapping.getProperty())).containsExactly(parameters);
    }

    private static String normalizeSql(String sql) {
        return sql.replaceAll("\\s+", " ").replaceAll("\\s*,\\s*", ", ").trim();
    }

    private static Pack pack(long id, String runId, String title, String createdAt) {
        Pack pack = new Pack();
        pack.setId(id);
        pack.setRunId(runId);
        pack.setTitle(title);
        pack.setCreatedAt(LocalDateTime.parse(createdAt));
        return pack;
    }
}
