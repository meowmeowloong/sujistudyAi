package com.sujistudy.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.sujistudy.auth.UserContext;
import com.sujistudy.llm.LlmConfigService;
import com.sujistudy.llm.LlmConfigService.AllConfigView;
import com.sujistudy.llm.ModelCapability;
import com.sujistudy.llm.ModelConnectivityService;
import com.sujistudy.llm.ModelConnectivityService.ConnectivityResult;
import com.sujistudy.llm.ModelConnectivityService.ModelsResult;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/me/llm-config")
public class LlmConfigController {

    private final LlmConfigService configs;
    private final ModelConnectivityService connectivity;

    public LlmConfigController(LlmConfigService configs, ModelConnectivityService connectivity) {
        this.configs = configs;
        this.connectivity = connectivity;
    }

    @GetMapping
    public AllConfigView get() {
        return configs.viewAll(UserContext.require());
    }

    @PutMapping
    public AllConfigView save(@RequestBody SaveRequest request) {
        return saveSlot(ModelCapability.CHAT.name(), request);
    }

    @PutMapping("/{capability}")
    public AllConfigView saveSlot(@PathVariable String capability, @RequestBody SaveRequest request) {
        Long userId = UserContext.require();
        configs.save(userId, ModelCapability.from(capability), request.baseUrl(), request.model(), request.apiKey());
        return configs.viewAll(userId);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete() {
        deleteSlot(ModelCapability.CHAT.name());
    }

    @DeleteMapping("/{capability}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteSlot(@PathVariable String capability) {
        configs.delete(UserContext.require(), ModelCapability.from(capability));
    }

    @PostMapping("/{capability}/test")
    public ConnectivityResult testSlot(@PathVariable String capability, @RequestBody SaveRequest request) {
        return connectivity.test(UserContext.require(), ModelCapability.from(capability),
                request.baseUrl(), request.model(), request.apiKey());
    }

    @PostMapping("/models")
    public ModelsResult listModels(@RequestBody ModelsRequest request) {
        return connectivity.listModels(UserContext.require(), request.baseUrl(), request.apiKey(), request.capability());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidArgument(IllegalArgumentException exception) {
        return Map.of("error", exception.getMessage());
    }

    public record SaveRequest(String baseUrl, String model, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
            String apiKey) {
        @Override
        public String toString() {
            return "SaveRequest[baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    public record ModelsRequest(String baseUrl, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey,
            String capability) {
        @Override
        public String toString() {
            return "ModelsRequest[baseUrl=" + baseUrl + ", capability=" + capability + "]";
        }
    }
}
