-- Existing attempts keep ordinal zero and remain the task's public primary attempt.
ALTER TABLE task_attempt
    ADD COLUMN attempt_no TINYINT NOT NULL DEFAULT 0,
    ADD COLUMN parent_attempt_id CHAR(36) NULL,
    ADD UNIQUE KEY uq_task_attempt_ordinal (task_id, attempt_no),
    ADD UNIQUE KEY uq_attempt_owner (id, task_id),
    ADD CONSTRAINT chk_reproduction_attempt CHECK (
        (attempt_no = 0 AND parent_attempt_id IS NULL)
        OR (attempt_no IN (1, 2) AND parent_attempt_id IS NOT NULL)
    );
ALTER TABLE task_attempt
    ADD CONSTRAINT fk_reproduction_parent FOREIGN KEY (parent_attempt_id, task_id) REFERENCES task_attempt(id, task_id),
    DROP INDEX task_id;
