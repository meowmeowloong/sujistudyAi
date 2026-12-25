package com.sujistudy.desktop;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.config.DesktopSchemaInitializer;
import com.sujistudy.config.SqliteTypeHandlers;
import com.sujistudy.entity.AdminAuditLog;
import com.sujistudy.entity.AssistantMessage;
import com.sujistudy.entity.AssistantSession;
import com.sujistudy.entity.IlearnSession;
import com.sujistudy.entity.Material;
import com.sujistudy.entity.MaterialBlock;
import com.sujistudy.entity.MockAttempt;
import com.sujistudy.entity.MockAttemptAnswer;
import com.sujistudy.entity.Pack;
import com.sujistudy.entity.PackPoint;
import com.sujistudy.entity.PackPointQuestion;
import com.sujistudy.entity.SystemModelConfig;
import com.sujistudy.entity.SystemSettings;
import com.sujistudy.entity.UploadSession;
import com.sujistudy.entity.User;
import com.sujistudy.entity.VideoEmphasis;
import com.sujistudy.entity.VideoEmphasisItem;
import com.sujistudy.mapper.AdminAuditLogMapper;
import com.sujistudy.mapper.AssistantMessageMapper;
import com.sujistudy.mapper.AssistantSessionMapper;
import com.sujistudy.mapper.IlearnSessionMapper;
import com.sujistudy.mapper.KnowledgeMapper;
import com.sujistudy.mapper.KnowledgeMapper.KnowledgeRow;
import com.sujistudy.mapper.MaterialBlockMapper;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.mapper.MockAttemptAnswerMapper;
import com.sujistudy.mapper.MockAttemptMapper;
import com.sujistudy.mapper.PackMapper;
import com.sujistudy.mapper.PackPointMapper;
import com.sujistudy.mapper.PackPointQuestionMapper;
import com.sujistudy.mapper.SystemModelConfigMapper;
import com.sujistudy.mapper.SystemSettingsMapper;
import com.sujistudy.mapper.UploadSessionMapper;
import com.sujistudy.mapper.UserLlmConfigMapper;
import com.sujistudy.mapper.UserMapper;
import com.sujistudy.mapper.UserQuotaMapper;
import com.sujistudy.mapper.VideoEmphasisItemMapper;
import com.sujistudy.mapper.VideoEmphasisMapper;
import com.sujistudy.model.MaterialType;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DesktopSqliteSchemaTest {

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() {
        Path dbFile = tempDir.resolve("sujistudy.db");
        String url = "jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/')
                + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=5000&foreign_keys=on";
        UnpooledDataSource dataSource = new UnpooledDataSource("org.sqlite.JDBC", url, null, null);
        this.dataSource = dataSource;

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setEnvironment(new Environment("desktop-test", new JdbcTransactionFactory(), dataSource));
        configuration.setDatabaseId("sqlite");
        configuration.setMapUnderscoreToCamelCase(true);
        SqliteTypeHandlers.register(configuration);
        for (Class<?> mapper : List.of(UserMapper.class, UserQuotaMapper.class, SystemSettingsMapper.class,
                SystemModelConfigMapper.class, UserLlmConfigMapper.class, IlearnSessionMapper.class,
                MaterialMapper.class, MaterialBlockMapper.class, UploadSessionMapper.class, KnowledgeMapper.class,
                PackMapper.class, PackPointMapper.class, PackPointQuestionMapper.class, VideoEmphasisMapper.class,
                VideoEmphasisItemMapper.class, AssistantSessionMapper.class, AssistantMessageMapper.class,
                MockAttemptMapper.class, MockAttemptAnswerMapper.class, AdminAuditLogMapper.class)) {
            configuration.addMapper(mapper);
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);

        new DesktopSchemaInitializer(dataSource).initialize();
    }

    @Test
    void initializesBaselineIdempotentlyAndRecordsSchemaVersion() throws Exception {
        new DesktopSchemaInitializer(dataSource).initialize();

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet version = statement.executeQuery(
                     "SELECT version, script, checksum FROM desktop_schema_version")) {
            assertThat(version.next()).isTrue();
            assertThat(version.getInt("version")).isEqualTo(1);
            assertThat(version.getString("script")).isEqualTo("V1__desktop_baseline.sql");
            assertThat(version.getString("checksum")).hasSize(64);
            assertThat(version.next()).isTrue();
            assertThat(version.getInt("version")).isEqualTo(2);
            assertThat(version.getString("script")).isEqualTo("V2__material_local_source_path.sql");
            assertThat(version.getString("checksum")).hasSize(64);
            assertThat(version.next()).isTrue();
            assertThat(version.getInt("version")).isEqualTo(3);
            assertThat(version.getString("script")).isEqualTo("V3__study_progress.sql");
            assertThat(version.getString("checksum")).hasSize(64);
            assertThat(version.next()).isTrue();
            assertThat(version.getInt("version")).isEqualTo(4);
            assertThat(version.getString("script")).isEqualTo("V4__flashcard_progress.sql");
            assertThat(version.getString("checksum")).hasSize(64);
            assertThat(version.next()).isFalse();
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet tables = statement.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
            List<String> names = new java.util.ArrayList<>();
            while (tables.next()) {
                names.add(tables.getString(1));
            }
            assertThat(names).contains("user", "material", "upload_session", "material_block", "question",
                    "harness_run", "agent_run", "pack", "pack_point", "pack_evidence", "pack_quick_ref",
                    "pack_contrast", "pack_contrast_evidence", "pack_point_progress", "mock_paper",
                    "mock_question", "mock_attempt",
                    "mock_attempt_answer", "video_segment", "video_frame", "a2a_task", "user_llm_config",
                    "user_quota", "video_summary", "video_summary_sentence", "point_supplement", "ilearn_session",
                    "assistant_session", "assistant_message", "system_settings", "system_model_config",
                    "user_study_preference", "paper_generation_job", "video_emphasis", "video_emphasis_item",
                    "pack_emphasis", "pack_point_question", "admin_audit_log", "pack_flashcard_progress",
                    "desktop_schema_version");
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet columns = statement.executeQuery("SELECT local_source_path FROM material LIMIT 1")) {
            assertThat(columns.next()).isFalse();
        } catch (Exception exception) {
            throw new AssertionError("material.local_source_path column is missing", exception);
        }
    }

    @Test
    void persistsUsersWithDefaultsSearchEscapingAndTimestamps() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            UserMapper users = session.getMapper(UserMapper.class);
            LocalDateTime explicit = LocalDateTime.of(2026, 12, 2, 10, 15, 0);
            User alice = new User();
            alice.setUsername("alice_100%");
            alice.setEmail("alice@jlu.edu.cn");
            alice.setPasswordHash("hash-a");
            alice.setRole("ADMIN");
            alice.setStatus("ACTIVE");
            alice.setCreatedAt(explicit);
            users.insert(alice);
            assertThat(alice.getId()).isNotNull();

            User bob = new User();
            bob.setUsername("bob");
            bob.setPasswordHash("hash-b");
            bob.setRole("USER");
            bob.setStatus("ACTIVE");
            users.insert(bob);
            assertThat(users.selectById(bob.getId()).getCreatedAt()).isNotNull();

            User loaded = users.selectByUsername("alice_100%");
            assertThat(loaded.getCreatedAt()).isEqualTo(explicit);
            assertThat(users.selectByEmail("alice@jlu.edu.cn").getId()).isEqualTo(alice.getId());
            assertThat(users.selectIdById(alice.getId())).isEqualTo(alice.getId());
            assertThat(users.searchPage("alice", 0, 10)).extracting(User::getUsername)
                    .containsExactly("alice_100%");
            assertThat(users.searchPage("alice!_100!%", 0, 10)).extracting(User::getUsername)
                    .containsExactly("alice_100%");
            assertThat(users.countByKeyword("bob")).isEqualTo(1L);
            assertThat(users.countByKeyword(null)).isEqualTo(2L);
            assertThat(users.countActiveAdmins()).isEqualTo(1L);

            assertThat(users.updatePasswordHash(alice.getId(), "hash-a2")).isEqualTo(1);
            assertThat(users.incrementTokenVersion(alice.getId())).isEqualTo(1);
            users.updateAdminFields(bob.getId(), "DISABLED", "ADMIN", 5, false);
            User updatedBob = users.selectById(bob.getId());
            assertThat(updatedBob.getStatus()).isEqualTo("DISABLED");
            assertThat(updatedBob.getRole()).isEqualTo("ADMIN");
            assertThat(updatedBob.getDailyQuotaOverride()).isEqualTo(5);
            users.updateAdminFields(bob.getId(), null, null, null, true);
            assertThat(users.selectById(bob.getId()).getDailyQuotaOverride()).isNull();
        }
    }

    @Test
    void persistsQuotaWithLocalDateUpsertAndTodayLookup() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            UserQuotaMapper quota = session.getMapper(UserQuotaMapper.class);
            LocalDate today = quota.today();
            assertThat(today).isNotNull();
            assertThat(today).isBetween(LocalDate.now().minusDays(1), LocalDate.now().plusDays(1));

            quota.ensureDate(7L, today);
            quota.ensureDate(7L, today);
            assertThat(quota.usedOn(7L, today)).isZero();
            assertThat(quota.increment(7L, today, 20)).isEqualTo(1);
            assertThat(quota.increment(7L, today, 1)).isEqualTo(0);
            assertThat(quota.usedOn(7L, today)).isEqualTo(1);
            assertThat(quota.usedToday(7L)).isEqualTo(1);
            assertThat(quota.deleteToday(7L, today)).isEqualTo(1);
            assertThat(quota.usedOn(7L, today)).isNull();
        }
    }

    @Test
    void upsertsSystemSettingsModelSlotsAndIlearnSession() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            SystemSettingsMapper settings = session.getMapper(SystemSettingsMapper.class);
            settings.ensureRow();
            settings.ensureRow();
            SystemSettings row = settings.find();
            assertThat(row).isNotNull();
            assertThat(row.isInitialized()).isFalse();
            assertThat(row.getUpdatedAt()).isNotNull();

            row.setInitialized(true);
            row.setDeployMode("desktop");
            row.setRegistrationMode("open");
            row.setAllowedEmailDomains("jlu.edu.cn");
            row.setDefaultDailyQuota(30);
            row.setEmailVerifyEnabled(true);
            assertThat(settings.upsert(row)).isEqualTo(1);
            SystemSettings reloaded = settings.find();
            assertThat(reloaded.isInitialized()).isTrue();
            assertThat(reloaded.getDeployMode()).isEqualTo("desktop");
            assertThat(reloaded.getDefaultDailyQuota()).isEqualTo(30);
            assertThat(reloaded.isEmailVerifyEnabled()).isTrue();

            SystemModelConfigMapper systemModels = session.getMapper(SystemModelConfigMapper.class);
            systemModels.upsertSlot("CHAT", "https://chat.example/v1", "model-a", "cipher-a");
            systemModels.upsertSlot("CHAT", "https://chat.example/v2", "model-b", "cipher-b");
            SystemModelConfig systemModel = systemModels.findByCapability("CHAT");
            assertThat(systemModel.getBaseUrl()).isEqualTo("https://chat.example/v2");
            assertThat(systemModel.getApiKeyCipher()).isEqualTo("cipher-b");
            assertThat(systemModel.getUpdatedAt()).isNotNull();
            systemModels.updateSlotEndpoint("CHAT", "https://chat.example/v3", "model-c");
            assertThat(systemModels.findByCapability("CHAT").getModel()).isEqualTo("model-c");
            assertThat(systemModels.listAll()).hasSize(1);
            assertThat(systemModels.deleteSlot("CHAT")).isEqualTo(1);

            UserLlmConfigMapper userModels = session.getMapper(UserLlmConfigMapper.class);
            userModels.upsertSlot(7L, "CHAT", "https://user.example/v1", "u-model", "u-cipher");
            userModels.upsertSlot(7L, "OCR", "https://user.example/ocr", "ocr-model", "ocr-cipher");
            userModels.upsertSlot(7L, "CHAT", "https://user.example/v2", "u-model-2", "u-cipher-2");
            assertThat(userModels.listByUser(7L)).hasSize(2);
            assertThat(userModels.findByUserAndCapability(7L, "CHAT").getModel()).isEqualTo("u-model-2");
            assertThat(userModels.findByUserAndCapability(7L, "CHAT").getUpdatedAt()).isNotNull();
            userModels.updateSlotEndpoint(7L, "CHAT", "https://user.example/v3", "u-model-3");
            assertThat(userModels.findByUserAndCapability(7L, "CHAT").getModel()).isEqualTo("u-model-3");
            assertThat(userModels.deleteSlot(7L, "OCR")).isEqualTo(1);

            IlearnSessionMapper ilearn = session.getMapper(IlearnSessionMapper.class);
            ilearn.upsert(7L, "张三", "20220001", "计算机学院", "cipher-1");
            ilearn.upsert(7L, "李四", "20220002", "软件学院", "cipher-2");
            IlearnSession ilearnRow = ilearn.selectById(7L);
            assertThat(ilearnRow.getStudentName()).isEqualTo("李四");
            assertThat(ilearnRow.getCookiesCipher()).isEqualTo("cipher-2");
            assertThat(ilearnRow.getUpdatedAt()).isNotNull();
        }
    }

    @Test
    void persistsMaterialsBlocksUploadSessionsPacksAndVideoEmphasisWithCascade() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            MaterialMapper materials = session.getMapper(MaterialMapper.class);
            Material material = new Material();
            material.setUserId(7L);
            material.setTitle("期末讲义");
            material.setMaterialType(MaterialType.LECTURE_PDF);
            material.setStatus("READY");
            materials.insert(material);
            assertThat(material.getId()).isNotNull();
            Material loaded = materials.selectById(material.getId());
            assertThat(loaded.getCreatedAt()).isNotNull();
            assertThat(loaded.getMaterialType()).isEqualTo(MaterialType.LECTURE_PDF);

            MaterialBlockMapper blocks = session.getMapper(MaterialBlockMapper.class);
            MaterialBlock block = new MaterialBlock();
            block.setMaterialId(material.getId());
            block.setBlockType("TABLE");
            block.setPageNo(1);
            block.setBlockIndex(0);
            block.setText("表格内容");
            blocks.insert(block);
            assertThat(blocks.selectList(Wrappers.<MaterialBlock>lambdaQuery()
                    .eq(MaterialBlock::getMaterialId, material.getId()))).hasSize(1);

            UploadSessionMapper uploads = session.getMapper(UploadSessionMapper.class);
            UploadSession upload = new UploadSession();
            upload.setUploadId("upload-1");
            upload.setMaterialId(material.getId());
            upload.setTotalParts(2);
            upload.setDoneParts(0);
            upload.setStatus("INIT");
            upload.setFileHash("hash-1");
            upload.setFileSize(1024L);
            uploads.insert(upload);
            assertThat(uploads.updateDoneParts("upload-1", 1)).isEqualTo(1);
            List<UploadSessionMapper.ActiveSession> active = uploads.selectActiveByUserId(7L);
            assertThat(active).hasSize(1);
            assertThat(active.get(0).materialType()).isEqualTo(MaterialType.LECTURE_PDF);
            assertThat(active.get(0).createdAt()).isNotNull();

            PackMapper packs = session.getMapper(PackMapper.class);
            Pack pack = new Pack();
            pack.setRunId("run-1");
            pack.setTitle("复习笔记");
            pack.setStatus("DONE");
            packs.insert(pack);
            assertThat(pack.getId()).isNotNull();

            PackPointMapper points = session.getMapper(PackPointMapper.class);
            PackPoint point = new PackPoint();
            point.setPackId(pack.getId());
            point.setPointName("TCP 三次握手");
            point.setConclusion("先发 SYN");
            point.setStatus("DONE");
            point.setOrderIndex(0);
            point.setExamPaperHits(2);
            point.setPastExamHits(1);
            point.setTotalQuestionHits(3);
            point.setExamHeatScore(1.5);
            point.setExamYearsJson("[\"2024\",\"2025\"]");
            points.insert(point);
            PackPoint loadedPoint = points.selectById(point.getId());
            assertThat(loadedPoint.getExamHeatScore()).isEqualTo(1.5);
            assertThat(loadedPoint.getExamYearsJson()).contains("2025");

            PackPointQuestionMapper pointQuestions = session.getMapper(PackPointQuestionMapper.class);
            PackPointQuestion pointQuestion = new PackPointQuestion();
            pointQuestion.setPackId(pack.getId());
            pointQuestion.setPointId(point.getId());
            pointQuestion.setMaterialId(material.getId());
            pointQuestion.setQuestionId(99L);
            pointQuestion.setSourceType("PAST_EXAM");
            pointQuestion.setIsRepeatStem(true);
            pointQuestions.insert(pointQuestion);
            assertThat(pointQuestions.selectList(Wrappers.<PackPointQuestion>lambdaQuery()
                    .eq(PackPointQuestion::getPointId, point.getId()))).hasSize(1);

            VideoEmphasisMapper emphasisMapper = session.getMapper(VideoEmphasisMapper.class);
            VideoEmphasis emphasis = new VideoEmphasis();
            emphasis.setMaterialId(material.getId());
            emphasis.setStatus("GENERATING");
            emphasisMapper.insert(emphasis);
            VideoEmphasisItemMapper itemMapper = session.getMapper(VideoEmphasisItemMapper.class);
            VideoEmphasisItem item = new VideoEmphasisItem();
            item.setEmphasisId(emphasis.getId());
            item.setSeq(1);
            item.setCategory("MUST_TEST");
            item.setSummary("重点");
            item.setQuoteText("必考");
            item.setMatchedKeywords("必考");
            item.setStartMs(1000L);
            item.setEndMs(2000L);
            item.setSegmentIds("1");
            itemMapper.insert(item);
            assertThat(itemMapper.selectList(Wrappers.<VideoEmphasisItem>lambdaQuery()
                    .eq(VideoEmphasisItem::getEmphasisId, emphasis.getId()))).hasSize(1);

            assertThat(materials.deleteById(material.getId())).isEqualTo(1);
            assertThat(emphasisMapper.selectById(emphasis.getId())).isNull();
            assertThat(itemMapper.selectById(item.getId())).isNull();
        }
    }

    @Test
    void calculatesKnowledgeWithSqliteWindowTrimAndCaseSensitiveGrouping() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            MockAttemptMapper attempts = session.getMapper(MockAttemptMapper.class);
            MockAttemptAnswerMapper answers = session.getMapper(MockAttemptAnswerMapper.class);
            LocalDateTime now = LocalDateTime.now();

            MockAttempt recent = attempt(attempts, 7L, "run-1", now.minusDays(5));
            answer(answers, recent.getId(), 1, "DNS", false);
            answer(answers, recent.getId(), 2, "DNS ", false);
            answer(answers, recent.getId(), 3, "dns", false);
            answer(answers, recent.getId(), 4, "TCP", true);
            answer(answers, recent.getId(), 5, "   ", false);

            MockAttempt old = attempt(attempts, 7L, "run-1", now.minusDays(40));
            answer(answers, old.getId(), 1, "HTTP", false);

            KnowledgeMapper knowledge = session.getMapper(KnowledgeMapper.class);
            List<KnowledgeRow> rows = knowledge.selectKnowledgeSince(7L, now.minusDays(30));
            assertThat(rows).isNotEmpty();
            assertThat(rows.get(0).totalAnswers()).isEqualTo(5);
            assertThat(rows.get(0).correctAnswers()).isEqualTo(1);
            assertThat(rows.stream().filter(row -> row.pointName() != null)
                    .map(KnowledgeRow::pointName).toList())
                    .containsExactlyInAnyOrder("DNS", "dns");

            List<KnowledgeRow> byRun = knowledge.selectKnowledgeByRunSince(7L, "run-1", now.minusDays(30));
            assertThat(byRun.get(0).totalAnswers()).isEqualTo(5);
            assertThat(byRun.stream().filter(row -> "HTTP".equals(row.pointName())).toList()).isEmpty();
        }
    }

    @Test
    void persistsAssistantSessionsMessagesAndAuditLogsResponsiveToDateFilters() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            AssistantSessionMapper sessions = session.getMapper(AssistantSessionMapper.class);
            AssistantMessageMapper messages = session.getMapper(AssistantMessageMapper.class);
            String sessionId = UUID.randomUUID().toString();
            AssistantSession assistantSession = new AssistantSession();
            assistantSession.setId(sessionId);
            assistantSession.setRunId("run-1");
            assistantSession.setUserId(7L);
            assistantSession.setTitle("新对话");
            assistantSession.setMessageCount(0);
            assistantSession.setCreatedAt(LocalDateTime.of(2026, 12, 2, 10, 15, 0));
            assistantSession.setUpdatedAt(LocalDateTime.of(2026, 12, 2, 10, 15, 0));
            sessions.insert(assistantSession);

            AssistantMessage message = new AssistantMessage();
            message.setSessionId(sessionId);
            message.setRole("user");
            message.setContent("三次握手怎么开始？");
            message.setCreatedAt(LocalDateTime.of(2026, 12, 2, 10, 16, 0));
            messages.insert(message);
            assertThat(messages.selectById(message.getId()).getCreatedAt())
                    .isEqualTo(LocalDateTime.of(2026, 12, 2, 10, 16, 0));

            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement();
                 ResultSet columns = statement.executeQuery(
                         "SELECT parent_session_id, branch_up_to_msg_id FROM assistant_session")) {
                assertThat(columns.next()).isTrue();
                assertThat(columns.getString("parent_session_id")).isNull();
                assertThat(columns.getObject("branch_up_to_msg_id")).isNull();
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }

            assertThat(sessions.deleteById(sessionId)).isEqualTo(1);
            assertThat(messages.selectById(message.getId())).isNull();

            AdminAuditLogMapper audit = session.getMapper(AdminAuditLogMapper.class);
            AdminAuditLog first = new AdminAuditLog(null, 1L, "admin", "USER_CREATED", "USER", "2",
                    "创建账号", "127.0.0.1", null);
            assertThat(audit.insert(first)).isEqualTo(1);
            AdminAuditLog second = new AdminAuditLog(null, 1L, "admin", "USER_UPDATED", "USER", "2",
                    "更新账号", "127.0.0.1", null);
            assertThat(audit.insert(second)).isEqualTo(1);
            LocalDateTime from = LocalDateTime.now().minusMinutes(5);
            LocalDateTime through = LocalDateTime.now().plusMinutes(5);
            assertThat(audit.count("USER_CREATED", from, through)).isEqualTo(1);
            List<AdminAuditLog> page = audit.searchPage(null, from, through, 0, 10);
            assertThat(page).hasSize(2);
            assertThat(page.get(0).createdAt()).isNotNull();
            assertThat(audit.searchPage("USER_UPDATED", from, through, 0, 10)).hasSize(1);
        }
    }

    @Test
    void enforcesForeignKeysAndUniqueConstraints() {
        try (SqlSession session = sessionFactory.openSession(true)) {
            AssistantMessageMapper messages = session.getMapper(AssistantMessageMapper.class);
            AssistantMessage orphan = new AssistantMessage();
            orphan.setSessionId("missing-session");
            orphan.setRole("user");
            orphan.setContent("孤儿消息");
            assertThatThrownBy(() -> messages.insert(orphan)).isInstanceOf(RuntimeException.class);

            UserMapper users = session.getMapper(UserMapper.class);
            User duplicateA = new User();
            duplicateA.setUsername("duplicate");
            duplicateA.setPasswordHash("a");
            users.insert(duplicateA);
            User duplicateB = new User();
            duplicateB.setUsername("duplicate");
            duplicateB.setPasswordHash("b");
            assertThatThrownBy(() -> users.insert(duplicateB)).isInstanceOf(RuntimeException.class);
        }
    }

    private static MockAttempt attempt(MockAttemptMapper mapper, Long userId, String runId, LocalDateTime createdAt) {
        MockAttempt attempt = new MockAttempt();
        attempt.setRunId(runId);
        attempt.setUserId(userId);
        attempt.setPaperId(1L);
        attempt.setAnswerPaperId(2L);
        attempt.setCreatedAt(createdAt);
        mapper.insert(attempt);
        assertThat(attempt.getId()).isNotNull();
        return attempt;
    }

    private static void answer(MockAttemptAnswerMapper mapper, Long attemptId, int questionNo,
                               String pointName, boolean correct) {
        MockAttemptAnswer answer = new MockAttemptAnswer();
        answer.setAttemptId(attemptId);
        answer.setQuestionNo(questionNo);
        answer.setPointName(pointName);
        answer.setCorrect(correct);
        mapper.insert(answer);
    }
}
