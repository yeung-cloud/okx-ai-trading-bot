ALTER TABLE trade_order ADD COLUMN fill_facts_pending BOOLEAN;
CREATE INDEX idx_order_fill_verification ON trade_order (user_name, exchange_mode, fill_facts_pending);
CREATE INDEX idx_order_fill_identity ON trade_order (user_name, exchange_mode, inst_id, okx_ord_id);
CREATE INDEX idx_fill_order_identity ON trade_fill (user_name, exchange_mode, inst_id, ord_id);
