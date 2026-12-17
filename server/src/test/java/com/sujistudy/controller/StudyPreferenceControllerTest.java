package com.sujistudy.controller;

import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.service.StudyPreferenceService;
import com.sujistudy.service.StudyPreferenceService.StudyPreferenceView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StudyPreferenceControllerTest {
    private static final long USER_ID = 7L;
    private static final String AUTH = "Bearer fixture-token";
    private static final String PATH = "/api/assistant/preferences";

    private final StudyPreferenceService service = mock(StudyPreferenceService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TokenService tokens = mock(TokenService.class);
        var claims = new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1);
        when(tokens.verify("fixture-token")).thenReturn(claims);
        mvc = MockMvcBuilders.standaloneSetup(new StudyPreferenceController(service))
                .addFilters(new AuthFilter(tokens))
                .build();
    }

    @Test
    void requiresLoginForListConfirmAndDelete() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON)
                .content("{\"prefKey\":\"explain_style\",\"prefValue\":\"先给结论\"}")).andExpect(status().isUnauthorized());
        mvc.perform(delete(PATH + "/explain_style")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void listsPreferencesForTheAuthenticatedUser() throws Exception {
        when(service.list(USER_ID)).thenReturn(List.of(
                new StudyPreferenceView(5L, "explain_style", "先给结论再推导", true, "2026-12-01T10:02:00")));

        mvc.perform(get(PATH).header("Authorization", AUTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(5))
                .andExpect(jsonPath("$[0].prefKey").value("explain_style"))
                .andExpect(jsonPath("$[0].prefValue").value("先给结论再推导"))
                .andExpect(jsonPath("$[0].confirmed").value(true))
                .andExpect(jsonPath("$[0].updatedAt").value("2026-12-01T10:02:00"));
        verify(service).list(USER_ID);
    }

    @Test
    void confirmsAPreferenceForTheAuthenticatedUser() throws Exception {
        when(service.confirm(eq(USER_ID), eq("explain_style"), eq("先给结论"), isNull()))
                .thenReturn(new StudyPreferenceView(5L, "explain_style", "先给结论", true,
                        "2026-12-01T10:02:00"));

        confirm("{\"prefKey\":\"explain_style\",\"prefValue\":\"先给结论\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.prefKey").value("explain_style"))
                .andExpect(jsonPath("$.prefValue").value("先给结论"))
                .andExpect(jsonPath("$.confirmed").value(true));
        verify(service).confirm(USER_ID, "explain_style", "先给结论", null);
    }

    @Test
    void forwardsExplicitConfirmationFlag() throws Exception {
        when(service.confirm(USER_ID, "explain_style", "先给结论", false))
                .thenReturn(new StudyPreferenceView(5L, "explain_style", "先给结论", false,
                        "2026-12-01T10:02:00"));

        confirm("{\"prefKey\":\"explain_style\",\"prefValue\":\"先给结论\",\"confirmed\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.confirmed").value(false));
        verify(service).confirm(USER_ID, "explain_style", "先给结论", false);
    }

    @Test
    void returnsBadRequestForMalformedOrRejectedRequests() throws Exception {
        confirm("{").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请求格式不正确，请检查偏好内容。"));
        confirm("")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").isNotEmpty());
        when(service.confirm(eq(USER_ID), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("请提供有效的偏好标识。"));
        confirm("{\"prefKey\":\"bad key\",\"prefValue\":\"值\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("请提供有效的偏好标识。"));
    }

    @Test
    void deletesAPreferenceForTheAuthenticatedUser() throws Exception {
        mvc.perform(delete(PATH + "/explain_style").header("Authorization", AUTH))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        verify(service).delete(USER_ID, "explain_style");
    }

    private ResultActions confirm(String body) throws Exception {
        return mvc.perform(put(PATH).header("Authorization", AUTH)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
