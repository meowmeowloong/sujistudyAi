package com.sujistudy.config;

import com.sujistudy.auth.AuthConfigService;
import com.sujistudy.auth.AuthFilter;
import com.sujistudy.auth.DesktopIpcFilter;
import com.sujistudy.auth.TokenService;
import com.sujistudy.mapper.UserMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

@Configuration
public class AuthConfig {

    @Bean
    public FilterRegistrationBean<AuthFilter> authFilter(TokenService tokens, AuthConfigService config, UserMapper users) {
        var registration = new FilterRegistrationBean<>(new AuthFilter(tokens, config, users));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    @Bean
    @Profile("desktop")
    public FilterRegistrationBean<DesktopIpcFilter> desktopIpcFilter(
            @Value("${SUJISTUDY_DESKTOP_IPC_TOKEN:}") String ipcToken) {
        var registration = new FilterRegistrationBean<>(new DesktopIpcFilter(ipcToken));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        return registration;
    }
}
