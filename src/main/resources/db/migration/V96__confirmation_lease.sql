-- This lease delays only recovery of an in-flight confirmation. It grants no trading authority.
ALTER TABLE pending_order_state ADD COLUMN confirmation_until TIMESTAMP(6) NULL;
