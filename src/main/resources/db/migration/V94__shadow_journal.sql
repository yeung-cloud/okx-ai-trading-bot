CREATE TABLE quant_shadow_journal (
    event_id BIGINT NOT NULL PRIMARY KEY,
    owner_name VARCHAR(128) NOT NULL,
    venue VARCHAR(12) NOT NULL,
    decision_id VARCHAR(128) NOT NULL,
    inst_id VARCHAR(64) NOT NULL,
    strategy_version VARCHAR(32) NOT NULL,
    research_version VARCHAR(32) NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    as_of TIMESTAMP(6) NOT NULL,
    generated_at TIMESTAMP(6) NOT NULL,
    reference_price DECIMAL(38,18),
    input_json TEXT,
    prediction_json TEXT,
    labels_json TEXT,
    due_at TIMESTAMP(6),
    learned_at TIMESTAMP(6),
    revision INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX ix_shadow_owner ON quant_shadow_journal (owner_name,venue,as_of,event_id);
CREATE INDEX ix_shadow_decision ON quant_shadow_journal (owner_name,venue,decision_id,event_id);
CREATE INDEX ix_shadow_due ON quant_shadow_journal (venue,due_at,event_id);
CREATE INDEX ix_shadow_train ON quant_shadow_journal (owner_name,venue,inst_id,learned_at,event_id);
