package com.sujistudy.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
@ConfigurationProperties(prefix = "sujistudy.llm")
public class LlmRoutingProperties {

    private Fallback fallback = new Fallback();
    private Map<String, String> roleModels = new LinkedHashMap<>();

    public Fallback getFallback() {
        return fallback;
    }

    public void setFallback(Fallback fallback) {
        this.fallback = fallback == null ? new Fallback() : fallback;
    }

    public Map<String, String> getRoleModels() {
        return roleModels;
    }

    public void setRoleModels(Map<String, String> roleModels) {
        this.roleModels = roleModels == null ? new LinkedHashMap<>() : roleModels;
    }

    public String roleModel(String role) {
        if (role == null || role.isBlank() || roleModels == null) {
            return null;
        }
        String direct = roleModels.get(role);
        if (direct != null && !direct.isBlank()) {
            return direct.strip();
        }
        for (Map.Entry<String, String> entry : roleModels.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(role)
                    && entry.getValue() != null && !entry.getValue().isBlank()) {
                return entry.getValue().strip();
            }
        }
        return null;
    }

    public static class Fallback {
        private String baseUrl = "";
        private String apiKey = "";
        private String model = "";

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl == null ? "" : baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey == null ? "" : apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model == null ? "" : model;
        }

        public boolean isConfigured() {
            return baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank();
        }
    }
}
