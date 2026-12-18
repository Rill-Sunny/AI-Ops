ALTER TABLE test_task DROP CHECK chk_task_status,
    ADD COLUMN cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN parent_task_id CHAR(36) NULL,
    ADD UNIQUE KEY uq_task_id_project (id,project_id),
    ADD CONSTRAINT chk_task_status CHECK (status IN ('QUEUED','SUPERSEDED','PREPARING','PREPARED',
        'PREPARATION_FAILED','CLEANUP_FAILED','STOPPED','RECOVERY_REQUIRED','CANCELLED'));
ALTER TABLE test_task
    ADD CONSTRAINT fk_task_rerun_parent FOREIGN KEY (parent_task_id,project_id) REFERENCES test_task(id,project_id);
