CREATE TABLE model_budget_account (
    account_key VARCHAR(40) PRIMARY KEY,
    committed_micros BIGINT NOT NULL DEFAULT 0,
    CHECK (committed_micros >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE model_call_charge (
    attempt_id CHAR(36) NOT NULL,
    call_number INT NOT NULL,
    account_key VARCHAR(40) NOT NULL,
    reserved_micros BIGINT NOT NULL,
    usage_micros BIGINT NULL,
    PRIMARY KEY (attempt_id, call_number),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id),
    FOREIGN KEY (account_key) REFERENCES model_budget_account(account_key),
    CHECK (reserved_micros > 0),
    CHECK (usage_micros IS NULL OR usage_micros >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
