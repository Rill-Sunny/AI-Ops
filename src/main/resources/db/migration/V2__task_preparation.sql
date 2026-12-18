ALTER TABLE test_task DROP CHECK test_task_chk_1,
    ADD CONSTRAINT chk_task_status CHECK (status IN
        ('QUEUED', 'PREPARING', 'PREPARED', 'PREPARATION_FAILED', 'CLEANUP_FAILED', 'STOPPED'));

CREATE TABLE task_preparation (
    attempt_id CHAR(36) PRIMARY KEY,
    manifest_json JSON NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    failure_code VARCHAR(64) NULL,
    result_json JSON NOT NULL,
    business_result VARCHAR(24) NOT NULL DEFAULT 'NOT_RUN',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE preparation_event (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    attempt_id CHAR(36) NOT NULL,
    stage VARCHAR(40) NOT NULL,
    state VARCHAR(24) NOT NULL,
    detail_json JSON NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE build_test_report (
    attempt_id CHAR(36) NOT NULL,
    kind VARCHAR(24) NOT NULL,
    report_json JSON NOT NULL,
    PRIMARY KEY (attempt_id, kind),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE environment_resource (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    attempt_id CHAR(36) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    resource_name VARCHAR(160) NOT NULL,
    resource_id VARCHAR(160) NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PLANNED',
    UNIQUE KEY uq_owned_resource (attempt_id, kind, resource_name),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
