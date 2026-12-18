ALTER TABLE task_preparation ADD state_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE runner_command (
    attempt_id CHAR(36) NOT NULL,
    command_type VARCHAR(16) NOT NULL,
    mode VARCHAR(24),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    requested_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    claimed_at TIMESTAMP(6),
    completed_at TIMESTAMP(6),
    PRIMARY KEY (attempt_id, command_type),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE attempt_step (
    attempt_id CHAR(36) NOT NULL,
    case_index INT NOT NULL,
    step_index INT NOT NULL,
    case_id VARCHAR(128) NOT NULL,
    step_id VARCHAR(128) NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    detail_json JSON,
    started_at TIMESTAMP(6),
    completed_at TIMESTAMP(6),
    PRIMARY KEY (attempt_id, case_index, step_index),
    FOREIGN KEY (attempt_id) REFERENCES task_attempt(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- Legacy completed attempts already contain the exact ordered step results.
INSERT INTO attempt_step (attempt_id, case_index, step_index, case_id, step_id, state, detail_json)
SELECT p.attempt_id, s.ci-1, s.si-1, s.case_id, s.step_id, s.outcome, s.detail
FROM task_preparation p JOIN JSON_TABLE(p.result_json, '$.execution.cases[*]' COLUMNS(
    ci FOR ORDINALITY, case_id VARCHAR(128) PATH '$.caseId',
    NESTED PATH '$.steps[*]' COLUMNS(si FOR ORDINALITY, step_id VARCHAR(128) PATH '$.id',
        outcome VARCHAR(24) PATH '$.outcome', detail JSON PATH '$'))) s ON TRUE
WHERE s.step_id IS NOT NULL AND s.outcome IS NOT NULL;

-- Surface the original timeline of every legacy attempt, including work that never finished.
INSERT INTO task_event(task_id,attempt_id,stage,state,detail_json,created_at)
SELECT a.task_id,e.attempt_id,e.stage,e.state,e.detail_json,e.created_at
FROM preparation_event e JOIN task_attempt a ON a.id=e.attempt_id
ORDER BY e.id;

-- An interrupted attempt may have only step completion events. Match one event to one
-- registered position. Ambiguous, unobserved, and already archived steps are left alone.
INSERT INTO attempt_step(attempt_id,case_index,step_index,case_id,step_id,state,detail_json,completed_at)
WITH matches AS (
    SELECT p.attempt_id,s.ci-1 AS case_index,s.si-1 AS step_index,s.case_id,s.step_id,
           e.state,e.detail_json->'$.step' AS detail,e.created_at,
           COUNT(*) OVER (PARTITION BY e.id) AS positions_for_event,
           COUNT(*) OVER (PARTITION BY p.attempt_id,s.ci,s.si) AS events_for_position
    FROM task_preparation p JOIN JSON_TABLE(p.manifest_json,'$.snapshot.cases[*]' COLUMNS(
        ci FOR ORDINALITY,case_id VARCHAR(128) PATH '$.definition.caseId',
        NESTED PATH '$.definition.steps[*]' COLUMNS(si FOR ORDINALITY,step_id VARCHAR(128) PATH '$.id'))) s ON TRUE
    JOIN preparation_event e ON e.attempt_id=p.attempt_id AND e.stage='BUSINESS_STEP'
        AND s.case_id COLLATE utf8mb4_bin=e.detail_json->>'$.caseId'
        AND s.step_id COLLATE utf8mb4_bin=e.detail_json->>'$.step.id'
        AND e.state=e.detail_json->>'$.step.outcome'
    WHERE e.state IN ('PASS','FAIL','ERROR','TIMEOUT','INCONCLUSIVE','NOT_RUN')
)
SELECT m.attempt_id,m.case_index,m.step_index,m.case_id,m.step_id,m.state,m.detail,m.created_at
FROM matches m LEFT JOIN attempt_step prior ON prior.attempt_id=m.attempt_id
    AND prior.case_index=m.case_index AND prior.step_index=m.step_index
WHERE m.positions_for_event=1 AND m.events_for_position=1 AND prior.attempt_id IS NULL;
