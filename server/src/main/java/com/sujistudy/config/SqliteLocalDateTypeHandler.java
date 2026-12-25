package com.sujistudy.config;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;

public class SqliteLocalDateTypeHandler extends BaseTypeHandler<LocalDate> {
    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, LocalDate parameter, JdbcType jdbcType)
            throws SQLException {
        ps.setString(i, parameter.toString());
    }

    @Override
    public LocalDate getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parse(rs.getString(columnName));
    }

    @Override
    public LocalDate getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parse(rs.getString(columnIndex));
    }

    @Override
    public LocalDate getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parse(cs.getString(columnIndex));
    }

    static LocalDate parse(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof LocalDate value) {
            return value;
        }
        if (raw instanceof Date value) {
            return value.toLocalDate();
        }
        String text = raw.toString().strip();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() >= 10) {
            text = text.substring(0, 10);
        }
        return LocalDate.parse(text);
    }
}
