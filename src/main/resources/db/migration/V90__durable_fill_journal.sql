-- Only new fills opt in. Historical receipt times cannot be inferred from local reconciliation times.
ALTER TABLE trade_order ADD COLUMN protection_trigger_price DECIMAL(38,18);
ALTER TABLE trade_fill ADD COLUMN journal_pending BOOLEAN;
ALTER TABLE trade_fill ADD COLUMN journal_role VARCHAR(64);
ALTER TABLE trade_fill ADD COLUMN journal_reference DECIMAL(38,18);
ALTER TABLE trade_fill ADD COLUMN exchange_fill_time TIMESTAMP(3);
ALTER TABLE single_symbol_execution_fill ADD COLUMN journal_pending BOOLEAN;
CREATE INDEX ix_trade_fill_to_publish ON trade_fill (exchange_mode, journal_pending, id);
CREATE INDEX ix_fixed_fill_to_publish ON single_symbol_execution_fill (journal_pending, id);
