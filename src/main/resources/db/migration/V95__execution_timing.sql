CREATE TABLE quant_execution_timing (
    signal_id VARCHAR(64) NOT NULL PRIMARY KEY,
    owner_name VARCHAR(128) NOT NULL,
    venue VARCHAR(12) NOT NULL,
    decision_id VARCHAR(128) NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    payload TEXT NOT NULL
);
CREATE INDEX ix_exec_timing_recent ON quant_execution_timing (owner_name,venue,observed_at,signal_id);
CREATE INDEX ix_exec_timing_decision ON quant_execution_timing (owner_name,venue,decision_id,observed_at);
