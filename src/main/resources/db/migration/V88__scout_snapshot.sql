CREATE TABLE quant_scout_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    venue VARCHAR(12) NOT NULL,
    scan_id VARCHAR(128) NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    scan_status VARCHAR(32) NOT NULL,
    coverage INT NOT NULL,
    alert_count INT NOT NULL,
    payload LONGBLOB NOT NULL,
    CONSTRAINT uq_scout_scan UNIQUE (venue, scan_id)
);
CREATE INDEX ix_scout_recent ON quant_scout_snapshot (venue, observed_at, id);
