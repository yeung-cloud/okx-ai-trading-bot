-- Receipts are queued on their own source rows, in the same transaction as the position or settlement.
-- NULL leaves legacy trades frozen and means no outstanding delivery.
ALTER TABLE single_symbol_trade_record ADD COLUMN journal_open_mode VARCHAR(12);
ALTER TABLE single_symbol_trade_record ADD COLUMN journal_open TEXT;
ALTER TABLE single_symbol_trade_record ADD COLUMN journal_exit_mode VARCHAR(12);
ALTER TABLE single_symbol_trade_record ADD COLUMN journal_exit TEXT;
ALTER TABLE close_position_record ADD COLUMN journal_exit_mode VARCHAR(12);
ALTER TABLE close_position_record ADD COLUMN journal_exit TEXT;
CREATE INDEX ix_fixed_journal_open ON single_symbol_trade_record (journal_open_mode, id);
CREATE INDEX ix_fixed_journal_exit ON single_symbol_trade_record (journal_exit_mode, id);
CREATE INDEX ix_close_journal_exit ON close_position_record (journal_exit_mode, id);
