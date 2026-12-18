-- Historical rows have no reliable first receipt time.
ALTER TABLE single_symbol_trade_record ADD COLUMN settlement_received_at TIMESTAMP(6) NULL;
