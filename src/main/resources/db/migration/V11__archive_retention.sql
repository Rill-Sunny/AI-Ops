CREATE TABLE attempt_archive (
    attempt_id CHAR(36) PRIMARY KEY,
    manifest_sha256 CHAR(64) NOT NULL,
    verified_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

ALTER TABLE test_task
    ADD important BOOLEAN NOT NULL DEFAULT FALSE,
    ADD retention_state VARCHAR(12) NOT NULL DEFAULT 'LIVE',
    ADD retention_due_at TIMESTAMP(6) NULL,
    ADD CHECK (retention_state IN ('LIVE','PURGING','EXPIRED')),
    ADD INDEX ix_retention(retention_state,important,retention_due_at);

-- Old terminal tasks use their last recorded lifecycle event as the retention anchor.
UPDATE test_task t LEFT JOIN task_attempt a ON a.task_id=t.id AND a.attempt_no=0
LEFT JOIN task_preparation p ON p.attempt_id=a.id
SET retention_due_at=TIMESTAMPADD(DAY,IF(t.status='STOPPED' AND p.business_result='PASS',30,90),
    COALESCE((SELECT MAX(e.created_at) FROM task_event e WHERE e.task_id=t.id),t.created_at))
WHERE (t.status IN ('SUPERSEDED','CANCELLED') AND a.id IS NULL)
   OR (t.status IN ('STOPPED','CANCELLED','PREPARATION_FAILED') AND p.result_json->>'$.cleanup'='VERIFIED')
   OR (t.status='PREPARATION_FAILED' AND p.state='FAILED' AND NOT EXISTS
       (SELECT 1 FROM environment_resource r WHERE r.attempt_id=a.id));
