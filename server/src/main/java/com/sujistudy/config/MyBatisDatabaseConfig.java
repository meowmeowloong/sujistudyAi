package com.sujistudy.config;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import org.apache.ibatis.mapping.DatabaseIdProvider;
import org.apache.ibatis.mapping.VendorDatabaseIdProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.util.Properties;

@Configuration(proxyBeanMethods = false)
public class MyBatisDatabaseConfig {

    @Bean
    public DatabaseIdProvider databaseIdProvider() {
        VendorDatabaseIdProvider provider = new VendorDatabaseIdProvider();
        Properties properties = new Properties();
        properties.setProperty("MySQL", "mysql");
        properties.setProperty("SQLite", "sqlite");
        provider.setProperties(properties);
        return provider;
    }

    @Bean
    @Profile("desktop")
    public ConfigurationCustomizer sqliteConfigurationCustomizer() {
        return configuration -> {
            if (configuration.getDatabaseId() == null || configuration.getDatabaseId().isBlank()) {
                configuration.setDatabaseId("sqlite");
            }
            SqliteTypeHandlers.register(configuration);
        };
    }
}
