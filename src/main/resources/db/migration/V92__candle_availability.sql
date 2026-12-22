-- The original creation date cannot establish when a revised OHLCV value became visible.
-- No historical backdating. Legacy bars without a receipt may only be used as post-hoc context.
ALTER TABLE market_candle_1m ADD COLUMN value_available_at TIMESTAMP(6);
