package com.sujistudy.config;

import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;

@Configuration
@Profile("desktop")
public class DesktopWebMvcConfig implements WebMvcConfigurer {

    private final WebProperties webProperties;

    public DesktopWebMvcConfig(WebProperties webProperties) {
        this.webProperties = webProperties;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations(webProperties.getResources().getStaticLocations())
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws IOException {
                        String clean = resourcePath == null ? "" : resourcePath;
                        while (clean.startsWith("/")) {
                            clean = clean.substring(1);
                        }
                        if (!clean.isEmpty() && !clean.endsWith("/")) {
                            Resource requested = location.createRelative(clean);
                            if (requested.exists() && requested.isReadable()) {
                                return requested;
                            }
                        }
                        if (clean.equals("api") || clean.startsWith("api/") || clean.contains(".")) {
                            return null;
                        }
                        Resource index = location.createRelative("index.html");
                        return index.exists() && index.isReadable() ? index : null;
                    }
                });
    }
}
