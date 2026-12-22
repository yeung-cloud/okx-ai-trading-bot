CREATE TABLE quant_decision_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    owner_name VARCHAR(128) NOT NULL,
    venue VARCHAR(12) NOT NULL,
    decision_id VARCHAR(128) NOT NULL,
    scan_id VARCHAR(128),
    agent_id BIGINT,
    inst_id VARCHAR(64),
    direction VARCHAR(12),
    stage VARCHAR(32) NOT NULL,
    reason_code VARCHAR(120),
    reference_price DECIMAL(38,18),
    rule_version VARCHAR(32) NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    facts TEXT NOT NULL,
    submission_id VARCHAR(128),
    pending_ref VARCHAR(64),
    execution_key VARCHAR(210),
    CONSTRAINT uq_quant_execution UNIQUE (owner_name, venue, execution_key),
    CONSTRAINT uq_quant_submission UNIQUE (owner_name, venue, submission_id)
);
CREATE INDEX ix_quant_event_lookup ON quant_decision_event (owner_name, venue, decision_id, id);
CREATE INDEX ix_quant_event_recent ON quant_decision_event (owner_name, venue, id);
CREATE INDEX ix_quant_event_scan ON quant_decision_event (owner_name, venue, scan_id, inst_id);
CREATE INDEX ix_quant_event_pending ON quant_decision_event (owner_name, venue, pending_ref, id);
CREATE INDEX ix_quant_event_urgent ON quant_decision_event (venue, observed_at, id);
