ALTER TABLE model_call_charge
    ADD COLUMN charge_kind ENUM('MODEL','SEARCH') NOT NULL DEFAULT 'MODEL',
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (attempt_id,charge_kind,call_number);
