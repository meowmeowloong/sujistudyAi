CREATE TABLE `user` (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    username VARCHAR(64) NOT NULL UNIQUE,
    email VARCHAR(255) NULL,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(16) NOT NULL DEFAULT 'USER',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    daily_quota_override INT NULL,
    token_version INT NOT NULL DEFAULT 1,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX uk_user_email ON `user` (email);

CREATE TABLE material (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id BIGINT NULL,
    title VARCHAR(200) NOT NULL,
    material_type VARCHAR(32) NOT NULL,
    object_key VARCHAR(255) NULL,
    duration_sec INT NULL,
    page_count INT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    preprocess_stage VARCHAR(32) NULL,
    preprocess_error VARCHAR(500) NULL,
    preprocess_attempt INT NOT NULL DEFAULT 0,
    ocr_pages_spec VARCHAR(200) NULL
);
CREATE INDEX idx_material_type ON material (material_type);
CREATE INDEX idx_material_status ON material (status);

CREATE TABLE upload_session (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    upload_id VARCHAR(64) NOT NULL UNIQUE,
    material_id BIGINT NOT NULL,
    total_parts INT NOT NULL DEFAULT 0,
    done_parts INT NOT NULL DEFAULT 0,
    object_key VARCHAR(255) NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'INIT',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    file_hash VARCHAR(128) NULL,
    file_size BIGINT NULL
);
CREATE INDEX idx_upload_session_material ON upload_session (material_id);

CREATE TABLE material_block (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    block_type VARCHAR(16) NOT NULL,
    page_no INT NULL,
    slide_no INT NULL,
    block_index INT NOT NULL,
    text TEXT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    CHECK (block_type IN ('TITLE', 'PARAGRAPH', 'LIST', 'IMAGE', 'TABLE'))
);
CREATE INDEX idx_material_block_material ON material_block (material_id);

CREATE TABLE question (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    question_no VARCHAR(32) NOT NULL,
    question_type VARCHAR(16) NULL,
    section VARCHAR(128) NULL,
    stem TEXT NOT NULL,
    options_json TEXT NULL,
    answer VARCHAR(512) NULL,
    image_refs_json TEXT NULL,
    page_no INT NULL,
    slide_no INT NULL,
    block_index INT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    source_type VARCHAR(16) NULL
);
CREATE INDEX idx_question_material ON question (material_id);

CREATE TABLE harness_run (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL,
    material_ids VARCHAR(512) NULL,
    failed_role VARCHAR(32) NULL,
    force_fail_batch INTEGER NOT NULL DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL,
    attempts INT NOT NULL DEFAULT 0,
    force_fail_role VARCHAR(32) NULL,
    user_id BIGINT NULL
);
CREATE INDEX idx_harness_run_user ON harness_run (user_id);

CREATE TABLE agent_run (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL,
    role VARCHAR(32) NOT NULL,
    step_index INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt INT NOT NULL DEFAULT 1,
    input_json TEXT NULL,
    output_json TEXT NULL,
    error_message TEXT NULL,
    token_usage INT NULL,
    started_at DATETIME NULL,
    finished_at DATETIME NULL,
    duration_ms BIGINT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    model_name VARCHAR(128) NULL,
    fallback_used INTEGER NOT NULL DEFAULT 0,
    prompt_snippet TEXT NULL,
    error_type VARCHAR(32) NULL,
    state_snapshot_json TEXT NULL
);
CREATE INDEX idx_agent_run_run ON agent_run (run_id);
CREATE INDEX idx_agent_run_role ON agent_run (run_id, role);

CREATE TABLE pack (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL UNIQUE,
    title VARCHAR(200) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    structure_json TEXT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE pack_point (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    pack_id BIGINT NOT NULL,
    section VARCHAR(200) NULL,
    point_name VARCHAR(400) NOT NULL,
    conclusion TEXT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DONE',
    order_index INT NOT NULL,
    exam_paper_hits INT NOT NULL DEFAULT 0,
    past_exam_hits INT NOT NULL DEFAULT 0,
    total_question_hits INT NOT NULL DEFAULT 0,
    exam_heat_score DOUBLE NOT NULL DEFAULT 0,
    exam_years_json VARCHAR(512) NULL
);
CREATE INDEX idx_pack_point_pack ON pack_point (pack_id);

CREATE TABLE pack_evidence (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    point_id BIGINT NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NULL,
    snippet VARCHAR(1024) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DONE',
    reason VARCHAR(200) NULL
);
CREATE INDEX idx_pack_evidence_point ON pack_evidence (point_id);

CREATE TABLE pack_quick_ref (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    pack_id BIGINT NOT NULL,
    content TEXT NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NOT NULL,
    order_index INT NOT NULL
);
CREATE INDEX idx_pack_quick_ref_pack ON pack_quick_ref (pack_id);

CREATE TABLE pack_contrast (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    pack_id BIGINT NOT NULL,
    title VARCHAR(200) NULL,
    left_name VARCHAR(200) NOT NULL,
    left_desc VARCHAR(1024) NULL,
    right_name VARCHAR(200) NOT NULL,
    right_desc VARCHAR(1024) NULL,
    order_index INT NOT NULL
);
CREATE INDEX idx_pack_contrast_pack ON pack_contrast (pack_id);

CREATE TABLE pack_contrast_evidence (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    contrast_id BIGINT NOT NULL,
    side VARCHAR(1) NOT NULL,
    ev_type VARCHAR(32) NOT NULL,
    locator_json VARCHAR(512) NULL,
    snippet VARCHAR(1024) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DONE',
    reason VARCHAR(200) NULL
);
CREATE INDEX idx_pack_contrast_evidence_contrast ON pack_contrast_evidence (contrast_id);

CREATE TABLE mock_paper (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL,
    description VARCHAR(1000) NULL,
    variant VARCHAR(16) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mock_paper_run ON mock_paper (run_id);

CREATE TABLE mock_question (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    paper_id BIGINT NOT NULL,
    question_no INT NOT NULL,
    question_type VARCHAR(32) NOT NULL,
    stem TEXT NOT NULL,
    options_json TEXT NULL,
    answer TEXT NULL,
    steps TEXT NULL,
    source_json TEXT NULL
);
CREATE INDEX idx_mock_question_paper ON mock_question (paper_id);

CREATE TABLE mock_attempt (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    paper_id BIGINT NOT NULL,
    answer_paper_id BIGINT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_mock_attempt_run_user ON mock_attempt (run_id, user_id, id);

CREATE TABLE mock_attempt_answer (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    attempt_id BIGINT NOT NULL,
    question_no INT NOT NULL,
    point_name VARCHAR(255) NULL,
    answer_text TEXT NULL,
    correct INTEGER NOT NULL,
    reasoning TEXT NULL
);
CREATE INDEX idx_mock_attempt_answer ON mock_attempt_answer (attempt_id);

CREATE TABLE video_segment (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    text TEXT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    speaker VARCHAR(32) NULL
);
CREATE INDEX idx_video_segment_material ON video_segment (material_id);

CREATE TABLE video_frame (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    ts_ms BIGINT NOT NULL,
    text TEXT NOT NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_video_frame_material ON video_frame (material_id, ts_ms);

CREATE TABLE a2a_task (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id VARCHAR(64) NOT NULL,
    context_id VARCHAR(64) NOT NULL,
    skill VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NULL,
    state VARCHAR(32) NOT NULL,
    request_json TEXT NOT NULL,
    error_message VARCHAR(1000) NULL,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL
);
CREATE UNIQUE INDEX uk_a2a_task_task_id ON a2a_task (task_id);
CREATE INDEX idx_a2a_task_context ON a2a_task (context_id);
CREATE INDEX idx_a2a_task_state ON a2a_task (state);

CREATE TABLE user_llm_config (
    user_id BIGINT NOT NULL,
    capability VARCHAR(16) NOT NULL DEFAULT 'CHAT',
    base_url VARCHAR(255) NOT NULL,
    model VARCHAR(128) NOT NULL,
    api_key_cipher VARCHAR(1024) NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, capability)
);

CREATE TABLE user_quota (
    user_id BIGINT NOT NULL,
    quota_date DATE NOT NULL,
    used_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, quota_date)
);

CREATE TABLE video_summary (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    error VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_video_summary_material UNIQUE (material_id),
    CONSTRAINT chk_video_summary_status CHECK (status IN ('GENERATING', 'READY', 'FAILED')),
    CONSTRAINT fk_video_summary_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE
);

CREATE TABLE video_summary_sentence (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    summary_id BIGINT NOT NULL,
    seq INT NOT NULL,
    text TEXT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    segment_ids TEXT NOT NULL,
    CONSTRAINT uk_video_summary_sentence_seq UNIQUE (summary_id, seq),
    CONSTRAINT fk_video_summary_sentence_summary FOREIGN KEY (summary_id) REFERENCES video_summary (id) ON DELETE CASCADE
);

CREATE TABLE point_supplement (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id VARCHAR(64) NOT NULL,
    point_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    mode VARCHAR(20) NOT NULL,
    content TEXT NOT NULL,
    sources_json TEXT NOT NULL,
    model VARCHAR(255) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_point_supplement_mode CHECK (mode IN ('MODEL_KNOWLEDGE', 'WEB_SEARCH')),
    CONSTRAINT fk_point_supplement_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
);
CREATE INDEX idx_point_supplement_run ON point_supplement (run_id);

CREATE TABLE ilearn_session (
    user_id BIGINT PRIMARY KEY,
    student_name VARCHAR(128) NULL,
    student_no VARCHAR(64) NULL,
    school_name VARCHAR(128) NULL,
    cookies_cipher TEXT NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE assistant_session (
    id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(64) NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(120) NOT NULL,
    message_count INT NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    session_summary TEXT NULL,
    summary_up_to_msg_id BIGINT NULL,
    parent_session_id VARCHAR(64) NULL,
    branch_up_to_msg_id BIGINT NULL
);
CREATE INDEX idx_assistant_session_user_run_updated ON assistant_session (user_id, run_id, updated_at);
CREATE INDEX idx_assistant_session_user_updated ON assistant_session (user_id, updated_at, id);

CREATE TABLE assistant_message (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id VARCHAR(36) NOT NULL,
    role VARCHAR(16) NOT NULL,
    content TEXT NOT NULL,
    citations_json TEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    tools_json TEXT NULL,
    CONSTRAINT fk_assistant_message_session FOREIGN KEY (session_id) REFERENCES assistant_session (id) ON DELETE CASCADE
);
CREATE INDEX idx_assistant_message_session_id ON assistant_message (session_id, id);

CREATE TABLE system_settings (
    id INTEGER PRIMARY KEY,
    initialized INTEGER NOT NULL DEFAULT 0,
    deploy_mode VARCHAR(16) NOT NULL DEFAULT 'local',
    registration_mode VARCHAR(16) NOT NULL DEFAULT 'open',
    allowed_email_domains VARCHAR(512) NOT NULL DEFAULT 'jlu.edu.cn',
    default_daily_quota INT NOT NULL DEFAULT 20,
    email_verify_enabled INTEGER NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE system_model_config (
    capability VARCHAR(16) PRIMARY KEY,
    base_url VARCHAR(255) NOT NULL,
    model VARCHAR(128) NOT NULL,
    api_key_cipher VARCHAR(1024) NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE user_study_preference (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id BIGINT NOT NULL,
    pref_key VARCHAR(64) NOT NULL,
    pref_value VARCHAR(1000) NOT NULL,
    confirmed INTEGER NOT NULL DEFAULT 0,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_user_study_preference_user_key UNIQUE (user_id, pref_key)
);

CREATE TABLE paper_generation_job (
    job_id VARCHAR(36) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    stage VARCHAR(24) NOT NULL,
    percent INT NOT NULL DEFAULT 0,
    estimated_ms BIGINT NOT NULL,
    error_message TEXT NULL,
    result_json TEXT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_paper_generation_job_user_run ON paper_generation_job (user_id, run_id, updated_at);

CREATE TABLE video_emphasis (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    material_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    error VARCHAR(500) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_video_emphasis_material UNIQUE (material_id),
    CONSTRAINT chk_video_emphasis_status CHECK (status IN ('GENERATING', 'READY', 'FAILED')),
    CONSTRAINT fk_video_emphasis_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE
);

CREATE TABLE video_emphasis_item (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    emphasis_id BIGINT NOT NULL,
    seq INT NOT NULL,
    category VARCHAR(16) NOT NULL,
    summary TEXT NOT NULL,
    quote_text TEXT NOT NULL,
    matched_keywords VARCHAR(512) NOT NULL DEFAULT '',
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    segment_ids TEXT NOT NULL,
    CONSTRAINT uk_video_emphasis_item_seq UNIQUE (emphasis_id, seq),
    CONSTRAINT chk_video_emphasis_item_category CHECK (category IN ('MUST_TEST', 'TRAP', 'SCOPE', 'HOMEWORK')),
    CONSTRAINT fk_video_emphasis_item_emphasis FOREIGN KEY (emphasis_id) REFERENCES video_emphasis (id) ON DELETE CASCADE
);
CREATE INDEX idx_video_emphasis_item_category ON video_emphasis_item (emphasis_id, category);

CREATE TABLE pack_emphasis (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    pack_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL,
    point_id BIGINT NULL,
    category VARCHAR(16) NOT NULL,
    summary TEXT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    order_index INT NOT NULL,
    CONSTRAINT fk_pack_emphasis_pack FOREIGN KEY (pack_id) REFERENCES pack (id) ON DELETE CASCADE,
    CONSTRAINT fk_pack_emphasis_material FOREIGN KEY (material_id) REFERENCES material (id) ON DELETE CASCADE,
    CONSTRAINT fk_pack_emphasis_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE SET NULL
);
CREATE INDEX idx_pack_emphasis_pack ON pack_emphasis (pack_id);
CREATE INDEX idx_pack_emphasis_material ON pack_emphasis (material_id);
CREATE INDEX idx_pack_emphasis_point ON pack_emphasis (point_id);

CREATE TABLE pack_point_question (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    pack_id BIGINT NOT NULL,
    point_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    year_tag VARCHAR(64) NULL,
    is_repeat_stem INTEGER NOT NULL DEFAULT 0,
    match_reason VARCHAR(200) NULL,
    CONSTRAINT uk_ppq_point_question UNIQUE (point_id, question_id),
    CONSTRAINT fk_ppq_pack FOREIGN KEY (pack_id) REFERENCES pack (id) ON DELETE CASCADE,
    CONSTRAINT fk_ppq_point FOREIGN KEY (point_id) REFERENCES pack_point (id) ON DELETE CASCADE
);
CREATE INDEX idx_ppq_pack ON pack_point_question (pack_id);
CREATE INDEX idx_ppq_point ON pack_point_question (point_id);

CREATE TABLE admin_audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    admin_user_id BIGINT NULL,
    admin_username VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_id VARCHAR(64) NULL,
    summary VARCHAR(512) NOT NULL,
    client_ip VARCHAR(64) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_admin_audit_created_at ON admin_audit_log (created_at);
CREATE INDEX idx_admin_audit_action_created_at ON admin_audit_log (action, created_at);
