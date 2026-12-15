-- Do not infer an exchange from legacy identifiers shared by DEMO and LIVE.
ALTER TABLE system_control_state ADD COLUMN state_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE trade_fill ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE account_bill ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE daily_risk_state ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE daily_risk_entry_claim ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE auto_trade_budget_reservation ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE pending_order_state ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE trade_order ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE close_position_record ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE account_ledger_sync_state ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';

ALTER TABLE exchange_position_state ADD COLUMN exchange_mode VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE exchange_position_state ADD CONSTRAINT uk_exchange_position_owner_mode UNIQUE (user_name, exchange_mode, inst_id, pos_side);
ALTER TABLE exchange_position_state DROP CONSTRAINT uk_exchange_position_owner;

ALTER TABLE trade_fill ADD CONSTRAINT uk_trade_fill_owner_trade_mode UNIQUE (user_name, exchange_mode, inst_id, trade_id);
ALTER TABLE trade_fill DROP CONSTRAINT uk_trade_fill_owner_trade;

ALTER TABLE account_bill ADD CONSTRAINT uk_account_bill_owner_mode UNIQUE (user_name, exchange_mode, bill_id);
ALTER TABLE account_bill DROP CONSTRAINT uk_account_bill_owner;

ALTER TABLE daily_risk_state ADD CONSTRAINT uk_daily_risk_owner_day_mode UNIQUE (user_name, exchange_mode, trade_day);
ALTER TABLE daily_risk_state DROP CONSTRAINT uk_daily_risk_owner_day;

ALTER TABLE daily_risk_entry_claim ADD CONSTRAINT uk_daily_risk_entry_mode UNIQUE (user_name, exchange_mode, trade_day, entry_key);
ALTER TABLE daily_risk_entry_claim DROP CONSTRAINT uk_daily_risk_entry;

ALTER TABLE trade_order ADD CONSTRAINT uk_trade_order_cl_ord_id_mode UNIQUE (exchange_mode, cl_ord_id);
ALTER TABLE trade_order DROP CONSTRAINT uk_trade_order_cl_ord_id;

ALTER TABLE close_position_record ADD CONSTRAINT uk_close_intent_owner_cl_ord_mode UNIQUE (user_name, exchange_mode, close_cl_ord_id);
ALTER TABLE close_position_record DROP CONSTRAINT uk_close_intent_owner_cl_ord;

ALTER TABLE close_position_record ADD CONSTRAINT uk_close_intent_owner_pending_mode UNIQUE (user_name, exchange_mode, pending_order_id);
ALTER TABLE close_position_record DROP CONSTRAINT uk_close_intent_owner_pending;

ALTER TABLE account_ledger_sync_state DROP PRIMARY KEY;
ALTER TABLE account_ledger_sync_state ADD PRIMARY KEY (user_name, exchange_mode);
