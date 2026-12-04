package com.sujistudy.knowledge;

import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.knowledge.KnowledgeView.WeakPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class KnowledgeControllerTest {
    private static final String PATH = "/api/me/knowledge";
    private static final long USER_ID = 7L;
    private static final String TOKEN = "fixture-token";
    private final KnowledgeStateService service = mock(KnowledgeStateService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        TokenService tokens = mock(TokenService.class);
        when(tokens.verify(TOKEN)).thenReturn(new TokenService.Claims(USER_ID, "fixture-user", "USER", 0, 1));
        mvc = MockMvcBuilders.standaloneSetup(new KnowledgeController(service))
                .addFilters(new AuthFilter(tokens)).build();
    }

    @Test
    void returnsTheAuthenticatedUsersProfileWithNumericAccuracyAndAnIsoTimestamp() throws Exception {
        when(service.getKnowledge(USER_ID)).thenReturn(new KnowledgeView(30, 4, 3, 0.75, List.of(
                new WeakPoint("TCP", 2, 1, 0.5, LocalDateTime.of(2026, 11, 28, 12, 0)))));

        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("userId", "99"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windowDays").value(30))
                .andExpect(jsonPath("$.totalAnswers").value(4))
                .andExpect(jsonPath("$.correctAnswers").value(3))
                .andExpect(jsonPath("$.accuracy").value(0.75))
                .andExpect(jsonPath("$.weakPoints.length()").value(1))
                .andExpect(jsonPath("$.weakPoints[0].pointName").value("TCP"))
                .andExpect(jsonPath("$.weakPoints[0].total").value(2))
                .andExpect(jsonPath("$.weakPoints[0].wrong").value(1))
                .andExpect(jsonPath("$.weakPoints[0].accuracy").value(0.5))
                .andExpect(jsonPath("$.weakPoints[0].lastAt").value("2026-11-28T12:00:00"));
    }

    @Test
    void returnsAnEmptyProfileWhenThereAreNoAnswers() throws Exception {
        when(service.getKnowledge(USER_ID)).thenReturn(KnowledgeView.empty());

        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windowDays").value(30))
                .andExpect(jsonPath("$.totalAnswers").value(0))
                .andExpect(jsonPath("$.correctAnswers").value(0))
                .andExpect(jsonPath("$.accuracy").value(0.0))
                .andExpect(jsonPath("$.weakPoints.length()").value(0));
    }

    @Test
    void requiresAuthentication() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }
}
