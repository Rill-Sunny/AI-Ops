CREATE TABLE setup_write_intent (
    attempt_id CHAR(36) NOT NULL,
    path VARCHAR(24) NOT NULL,
    request_sha256 CHAR(64) NOT NULL,
    idempotency_key CHAR(36) NOT NULL UNIQUE,
    state VARCHAR(16) NOT NULL,
    observed_status SMALLINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (attempt_id,path),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id),
    CHECK (path IN ('/auth/register','/auth/login')),
    CHECK (state IN ('INTENT','SENDING','OBSERVED','UNKNOWN')),
    CHECK ((state='OBSERVED' AND observed_status IS NOT NULL AND observed_status BETWEEN 100 AND 599)
           OR (state<>'OBSERVED' AND observed_status IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- An interrupted pre-journal initialization may have sent a POST without recording a reply.
-- Preserve that uncertainty without inventing a historical request, digest or idempotency key.
INSERT INTO task_event(task_id,attempt_id,stage,state,detail_json)
SELECT a.task_id,p.attempt_id,'SETUP_CHECKPOINT','UNKNOWN',JSON_OBJECT('reason','PRE_JOURNAL_INITIALIZATION')
FROM task_preparation p JOIN task_attempt a ON a.id=p.attempt_id
WHERE p.state='RUNNING'
AND EXISTS (SELECT 1 FROM preparation_event e WHERE e.attempt_id=p.attempt_id AND e.stage='INITIALIZATION' AND e.state='STARTED')
AND NOT EXISTS (SELECT 1 FROM preparation_event e WHERE e.attempt_id=p.attempt_id
    AND ((e.stage='INITIALIZATION' AND e.state='PASSED')
        OR (e.stage='INITIALIZATION_HTTP' AND (e.detail_json->>'$.path'='/auth/login'
            OR (e.detail_json->>'$.path'='/auth/register' AND e.state='FAILED')))));
