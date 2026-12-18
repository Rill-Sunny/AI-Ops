CREATE TABLE ci_event (
    project_id VARCHAR(64) NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    client_id VARCHAR(64) NOT NULL,
    payload_sha CHAR(64) NOT NULL,
    task_id CHAR(36) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (project_id, event_id),
    FOREIGN KEY (task_id) REFERENCES test_task(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE metric_client_binding (
    client_id VARCHAR(64) PRIMARY KEY,
    task_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NOT NULL,
    remaining INT NOT NULL,
    CHECK (remaining BETWEEN 0 AND 1000),
    FOREIGN KEY (client_id) REFERENCES api_client(id),
    FOREIGN KEY (task_id) REFERENCES test_task(id),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
