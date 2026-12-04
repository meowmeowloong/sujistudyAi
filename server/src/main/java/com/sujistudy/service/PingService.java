package com.sujistudy.service;

import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class PingService {

    private final JdbcTemplate jdbcTemplate;

    public PingService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public String checkDatabase() {
        jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        String version = jdbcTemplate.queryForObject(
                "SELECT version FROM flyway_schema_history WHERE success = 1 "
                        + "ORDER BY installed_rank DESC LIMIT 1", String.class);
        if (version == null) {
            throw new DataRetrievalFailureException("Flyway 迁移历史中没有版本号");
        }
        return version;
    }
}
