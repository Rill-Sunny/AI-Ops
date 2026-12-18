CREATE TABLE project (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    repository_uri VARCHAR(1024) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE project_version (
    project_id VARCHAR(64) NOT NULL,
    version VARCHAR(64) NOT NULL,
    source_sha CHAR(40) NOT NULL,
    openapi_sha256 CHAR(64) NOT NULL,
    openapi_json JSON NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (project_id, version),
    FOREIGN KEY (project_id) REFERENCES project(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE rule_version (
    project_id VARCHAR(64) NOT NULL,
    version VARCHAR(64) NOT NULL,
    rules_json JSON NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    confirmed_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (project_id, version),
    FOREIGN KEY (project_id) REFERENCES project(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE test_case_version (
    project_id VARCHAR(64) NOT NULL,
    case_id VARCHAR(64) NOT NULL,
    version VARCHAR(64) NOT NULL,
    project_version VARCHAR(64) NOT NULL,
    rule_version VARCHAR(64) NOT NULL,
    definition_json JSON NOT NULL,
    content_sha256 CHAR(64) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (project_id, case_id, version),
    FOREIGN KEY (project_id, project_version) REFERENCES project_version(project_id, version),
    FOREIGN KEY (project_id, rule_version) REFERENCES rule_version(project_id, version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE api_client (
    id VARCHAR(64) PRIMARY KEY,
    key_sha256 CHAR(64) NOT NULL UNIQUE,
    projects_json JSON NOT NULL,
    operations_json JSON NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE test_task (
    id CHAR(36) PRIMARY KEY,
    project_id VARCHAR(64) NOT NULL,
    client_id VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_sha256 CHAR(64) NOT NULL,
    snapshot_json JSON NOT NULL,
    snapshot_sha256 CHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'QUEUED',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_task_request (client_id, idempotency_key),
    INDEX ix_task_queue (status, created_at),
    FOREIGN KEY (project_id) REFERENCES project(id),
    FOREIGN KEY (client_id) REFERENCES api_client(id),
    CHECK (status IN ('QUEUED', 'PREPARING'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE task_attempt (
    id CHAR(36) PRIMARY KEY,
    task_id CHAR(36) NOT NULL UNIQUE,
    status VARCHAR(24) NOT NULL DEFAULT 'PREPARING',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (task_id) REFERENCES test_task(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE serial_slot (
    id INT PRIMARY KEY,
    active_task_id CHAR(36) NULL UNIQUE,
    FOREIGN KEY (active_task_id) REFERENCES test_task(id),
    CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
INSERT INTO serial_slot (id) VALUES (1);
