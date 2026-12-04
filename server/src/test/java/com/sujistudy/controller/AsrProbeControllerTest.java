package com.sujistudy.controller;

import com.sujistudy.asr.FfmpegAudioSlicer;
import com.sujistudy.asr.MagpieAsrProvider;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AsrProbeControllerTest {
    private final MagpieAsrProvider provider = mock(MagpieAsrProvider.class);
    private final FfmpegAudioSlicer slicer = mock(FfmpegAudioSlicer.class);
    private final MockMvc mvc =
            MockMvcBuilders.standaloneSetup(new AsrProbeController(provider, slicer)).build();

    @Test
    void returnsBothEndpointResults() throws Exception {
        when(provider.probe(eq("test-model"), any(Path.class))).thenReturn(
                new MagpieAsrProvider.ProbeResult("test-model",
                        new MagpieAsrProvider.ProbeEndpoint(200, true, true, null),
                        new MagpieAsrProvider.ProbeEndpoint(400, false, false, "Model does not exist")));

        mvc.perform(post("/api/asr/probe").contentType("application/json")
                        .content("{\"model\":\" test-model \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("test-model"))
                .andExpect(jsonPath("$.transcriptions.status").value(200))
                .andExpect(jsonPath("$.transcriptions.hasText").value(true))
                .andExpect(jsonPath("$.transcriptions.hasSegments").value(true))
                .andExpect(jsonPath("$.transcriptions.error").isEmpty())
                .andExpect(jsonPath("$.chat.status").value(400))
                .andExpect(jsonPath("$.chat.hasText").value(false))
                .andExpect(jsonPath("$.chat.hasSegments").value(false))
                .andExpect(jsonPath("$.chat.error").value("Model does not exist"));
    }

    @Test
    void rejectsBlankModelBeforeGeneratingAudio() throws Exception {
        mvc.perform(post("/api/asr/probe").contentType("application/json").content("{\"model\":\" \"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(provider, slicer);
    }
}
