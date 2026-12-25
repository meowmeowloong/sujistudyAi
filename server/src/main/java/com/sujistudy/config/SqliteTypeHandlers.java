package com.sujistudy.config;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.JdbcType;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

public final class SqliteTypeHandlers {
    private SqliteTypeHandlers() {
    }

    public static void register(Configuration configuration) {
        SqliteLocalDateTimeTypeHandler dateTime = new SqliteLocalDateTimeTypeHandler();
        SqliteLocalDateTypeHandler date = new SqliteLocalDateTypeHandler();
        SqliteInstantTypeHandler instant = new SqliteInstantTypeHandler();
        configuration.getTypeHandlerRegistry().register(LocalDateTime.class, dateTime);
        configuration.getTypeHandlerRegistry().register(LocalDate.class, date);
        configuration.getTypeHandlerRegistry().register(Instant.class, instant);
        configuration.getTypeHandlerRegistry().register(LocalDateTime.class, JdbcType.TIMESTAMP, dateTime);
        configuration.getTypeHandlerRegistry().register(LocalDate.class, JdbcType.DATE, date);
        configuration.getTypeHandlerRegistry().register(LocalDateTime.class, JdbcType.VARCHAR, dateTime);
        configuration.getTypeHandlerRegistry().register(LocalDate.class, JdbcType.VARCHAR, date);
    }
}
