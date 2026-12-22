CREATE TABLE quant_scan_delivery (
    venue VARCHAR(12) NOT NULL,
    scan_id VARCHAR(128) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (venue,scan_id,stage)
);
CREATE INDEX ix_scan_delivery_created ON quant_scan_delivery (created_at);
