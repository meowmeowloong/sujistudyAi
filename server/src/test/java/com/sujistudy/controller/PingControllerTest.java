package com.sujistudy.controller;

import com.sujistudy.service.PingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class PingControllerTest {

    @Mock
    private PingService pingService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new PingController(pingService)).build();
    }

    @Test
    void returnsSchemaVersionWhenDatabaseIsAvailable() throws Exception {
        when(pingService.checkDatabase()).thenReturn("1");

        mockMvc.perform(get("/api/ping"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"status":"ok","db":"ok","schema":"1"}
                        """, true));
    }

    @Test
    void returnsServiceUnavailableWhenDatabaseLookupFails() throws Exception {
        when(pingService.checkDatabase())
                .thenThrow(new DataAccessResourceFailureException("数据库不可用"));

        mockMvc.perform(get("/api/ping"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().json("""
                        {"status":"fail","db":"error"}
                        """, true));
    }
}
