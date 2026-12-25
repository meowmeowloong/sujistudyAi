package com.sujistudy.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Profile("desktop")
public class DesktopSchemaInitializer implements SmartInitializingSingleton {
    private static final Logger LOGGER = LoggerFactory.getLogger(DesktopSchemaInitializer.class);
    private static final String SCRIPT_PATTERN = "classpath*:db/migration-sqlite/V*.sql";
    private static final Pattern VERSION_PATTERN = Pattern.compile("^V(\\d+)__.*\\.sql$");

    private final DataSource dataSource;

    public DesktopSchemaInitializer(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void afterSingletonsInstantiated() {
        initialize();
    }

    public synchronized void initialize() {
        List<MigrationScript> scripts;
        try {
            scripts = loadScripts();
        } catch (IOException exception) {
            throw new IllegalStateException("读取 SQLite 迁移脚本失败", exception);
        }
        try (Connection connection = dataSource.getConnection()) {
            configureConnection(connection);
            ensureVersionTable(connection);
            for (MigrationScript script : scripts) {
                apply(connection, script);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("初始化 SQLite 桌面结构失败", exception);
        }
        LOGGER.info("桌面 SQLite 结构已就绪，共 {} 个迁移脚本", scripts.size());
    }

    private void configureConnection(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA busy_timeout = 5000");
        }
    }

    private void ensureVersionTable(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS desktop_schema_version (
                        version INTEGER PRIMARY KEY,
                        script VARCHAR(255) NOT NULL,
                        checksum VARCHAR(64) NOT NULL,
                        applied_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
        }
    }

    private void apply(Connection connection, MigrationScript script) throws SQLException {
        String existingChecksum = existingChecksum(connection, script.version());
        if (existingChecksum != null) {
            if (!existingChecksum.equals(script.checksum())) {
                throw new IllegalStateException("SQLite 迁移脚本校验和不匹配：V" + script.version()
                        + "，已记录 " + existingChecksum + "，当前 " + script.checksum());
            }
            return;
        }
        boolean autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            for (String sql : splitStatements(script.sql())) {
                statement.execute(sql);
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO desktop_schema_version (version, script, checksum)
                    VALUES (?, ?, ?)
                    """)) {
                insert.setInt(1, script.version());
                insert.setString(2, script.name());
                insert.setString(3, script.checksum());
                insert.executeUpdate();
            }
            connection.commit();
        } catch (SQLException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    private String existingChecksum(Connection connection, int version) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT checksum FROM desktop_schema_version WHERE version = ?")) {
            query.setInt(1, version);
            try (ResultSet resultSet = query.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private List<MigrationScript> loadScripts() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources(SCRIPT_PATTERN);
        List<MigrationScript> scripts = new ArrayList<>(resources.length);
        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null) {
                continue;
            }
            Matcher matcher = VERSION_PATTERN.matcher(filename);
            if (!matcher.matches()) {
                continue;
            }
            int version = Integer.parseInt(matcher.group(1));
            String sql;
            try (InputStream in = resource.getInputStream()) {
                sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            scripts.add(new MigrationScript(version, filename, sql, checksum(sql)));
        }
        scripts.sort(Comparator.comparingInt(MigrationScript::version));
        return scripts;
    }

    private static String checksum(String sql) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(sql.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前运行环境缺少 SHA-256 支持", exception);
        }
    }

    static List<String> splitStatements(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean singleQuote = false;
        boolean doubleQuote = false;
        boolean lineComment = false;
        boolean blockComment = false;
        for (int i = 0; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (lineComment) {
                current.append(ch);
                if (ch == '\n') {
                    lineComment = false;
                }
                continue;
            }
            if (blockComment) {
                current.append(ch);
                if (ch == '*' && next == '/') {
                    current.append(next);
                    i++;
                    blockComment = false;
                }
                continue;
            }
            if (!singleQuote && !doubleQuote) {
                if (ch == '-' && next == '-') {
                    lineComment = true;
                    current.append(ch);
                    continue;
                }
                if (ch == '/' && next == '*') {
                    blockComment = true;
                    current.append(ch);
                    continue;
                }
            }
            if (ch == '\'' && !doubleQuote) {
                if (singleQuote && next == '\'') {
                    current.append(ch).append(next);
                    i++;
                    continue;
                }
                singleQuote = !singleQuote;
                current.append(ch);
                continue;
            }
            if (ch == '"' && !singleQuote) {
                doubleQuote = !doubleQuote;
                current.append(ch);
                continue;
            }
            if (ch == ';' && !singleQuote && !doubleQuote) {
                addStatement(statements, current);
                continue;
            }
            current.append(ch);
        }
        addStatement(statements, current);
        return statements;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String text = current.toString().strip();
        if (!text.isEmpty()) {
            statements.add(text);
        }
        current.setLength(0);
    }

    private record MigrationScript(int version, String name, String sql, String checksum) {
    }
}
