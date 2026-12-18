CREATE TABLE task_performance_comparison (
    task_id CHAR(36) NOT NULL,
    profile VARCHAR(8) NOT NULL,
    report_sha256 CHAR(64) NOT NULL,
    report_json JSON NOT NULL,
    attached_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (task_id, profile),
    FOREIGN KEY (task_id) REFERENCES test_task(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
