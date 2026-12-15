CREATE TABLE quant_fund_research_journal (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_name VARCHAR(128) NOT NULL,
    revision BIGINT NOT NULL,
    event_kind VARCHAR(48) NOT NULL,
    snapshot_json TEXT NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_fund_owner_revision UNIQUE (user_name, revision)
);
