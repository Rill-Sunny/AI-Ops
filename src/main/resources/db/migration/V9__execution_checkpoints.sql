CREATE TABLE attempt_checkpoint (
    attempt_id CHAR(36) PRIMARY KEY,
    phase VARCHAR(24) NOT NULL,
    runtime_cipher MEDIUMTEXT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

ALTER TABLE attempt_step ADD binding_cipher MEDIUMTEXT NULL;

CREATE TABLE step_intent (
    attempt_id CHAR(36) NOT NULL,
    case_index INT NOT NULL,
    step_index INT NOT NULL,
    participant INT NOT NULL,
    method VARCHAR(8) NOT NULL,
    path VARCHAR(160) NOT NULL,
    request_sha256 CHAR(64) NOT NULL,
    idempotency_key CHAR(36) NOT NULL UNIQUE,
    state VARCHAR(16) NOT NULL,
    baseline_json JSON NOT NULL,
    response_cipher MEDIUMTEXT,
    verification_json JSON,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY(attempt_id,case_index,step_index,participant),
    FOREIGN KEY(attempt_id,case_index,step_index) REFERENCES attempt_step(attempt_id,case_index,step_index),
    CHECK(state IN ('INTENT','SENDING','OBSERVED','VERIFIED','UNKNOWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
