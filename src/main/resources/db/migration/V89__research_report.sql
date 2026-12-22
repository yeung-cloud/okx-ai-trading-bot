CREATE TABLE quant_research_report (
    owner_name VARCHAR(128) NOT NULL,
    venue VARCHAR(12) NOT NULL,
    event_id BIGINT NOT NULL,
    generated_at TIMESTAMP(6) NOT NULL,
    model_window BIGINT,
    finished BOOLEAN NOT NULL,
    payload LONGTEXT,
    PRIMARY KEY (owner_name, venue, event_id),
    CONSTRAINT uq_research_attempt UNIQUE (owner_name, venue, model_window)
);
