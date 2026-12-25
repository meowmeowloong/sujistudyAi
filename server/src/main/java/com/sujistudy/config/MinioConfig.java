package com.sujistudy.config;

import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("!desktop")
public class MinioConfig {

    @Bean
    public MinioClient minioClient(@Value("${SUJISTUDY_MINIO_ENDPOINT}") String endpoint,
                                   @Value("${SUJISTUDY_MINIO_ACCESS_KEY}") String accessKey,
                                   @Value("${SUJISTUDY_MINIO_SECRET_KEY}") String secretKey) {
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }
}
