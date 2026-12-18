-- Only an authorised start request assigns queue_seq. Its event id is the FIFO ticket.
ALTER TABLE test_task DROP CHECK chk_task_status,
    ADD COLUMN branch_name VARCHAR(255) COLLATE utf8mb4_bin NULL,
    ADD COLUMN superseded_by CHAR(36) NULL,
    ADD COLUMN queue_seq BIGINT NULL,
    ADD COLUMN state_version BIGINT NOT NULL DEFAULT 0,
    ADD UNIQUE KEY uq_task_queue_seq (queue_seq),
    ADD KEY ix_task_fifo (status, queue_seq),
    ADD KEY ix_branch_queue (project_id, branch_name, status),
    ADD CONSTRAINT fk_task_successor FOREIGN KEY (superseded_by) REFERENCES test_task(id),
    ADD CONSTRAINT chk_task_status CHECK (status IN ('QUEUED','SUPERSEDED','PREPARING','PREPARED',
        'PREPARATION_FAILED','CLEANUP_FAILED','STOPPED','RECOVERY_REQUIRED'));

ALTER TABLE task_attempt ADD COLUMN state_version BIGINT NOT NULL DEFAULT 0;

-- A V5 occupied slot initially has no lease. Only Linux/Windows workers created after migration
-- may own a new generation. A pre-migration execution must be reconciled before further work.
ALTER TABLE serial_slot
    ADD COLUMN lease_owner VARCHAR(96) NULL,
    ADD COLUMN lease_token CHAR(36) NULL,
    ADD COLUMN lease_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN lease_until TIMESTAMP(6) NULL,
    ADD CONSTRAINT chk_lease_shape CHECK (
        (lease_owner IS NULL AND lease_token IS NULL AND lease_until IS NULL)
        OR (active_task_id IS NOT NULL AND lease_owner IS NOT NULL AND lease_token IS NOT NULL AND lease_until IS NOT NULL));

CREATE TABLE task_event (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id CHAR(36) NOT NULL,
    attempt_id CHAR(36) NULL,
    stage VARCHAR(40) NOT NULL,
    state VARCHAR(24) NOT NULL,
    detail_json JSON NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY ix_event_task (task_id, id),
    FOREIGN KEY (task_id) REFERENCES test_task(id),
    FOREIGN KEY (attempt_id, task_id) REFERENCES task_attempt(id, task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
