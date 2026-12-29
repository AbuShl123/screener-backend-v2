-- V16 — A classification rule targets one exchange: (exchange, market, symbol) instead of (symbol, market).
--
-- Until now a rule applied on every exchange. Existing rules move to BINANCE, where they were written.
-- SQL cannot ask an exchange what it lists, so the symbols Binance doesn't list are spelled out below.
-- They come from a check of all rules against the live listings on 2026-12-29:
--   * FILECOINUSDT, PEPEUSDT futures  -> MEXC only
--   * PUMPFUNUSDT futures             -> MEXC and Bybit, so the rule is copied to both
--   * LYNUSDT futures                 -> listed nowhere (Binance is delisting it), deleted

ALTER TABLE classification_rules ADD COLUMN exchange VARCHAR(255);
ALTER TABLE classification_rules DROP CONSTRAINT IF EXISTS uq_rule_tier;

DELETE FROM classification_rules WHERE symbol = 'LYNUSDT' AND market = 'FUTURES';

UPDATE classification_rules
   SET exchange = CASE
       WHEN market = 'FUTURES' AND symbol IN ('FILECOINUSDT', 'PEPEUSDT', 'PUMPFUNUSDT') THEN 'MEXC'
       ELSE 'BINANCE' END;

INSERT INTO classification_rules (id, user_id, exchange, symbol, market, tier_no,
                                  min_notional, max_distance, created_at, updated_at)
SELECT gen_random_uuid(), user_id, 'BYBIT', symbol, market, tier_no,
       min_notional, max_distance, created_at, updated_at
  FROM classification_rules
 WHERE symbol = 'PUMPFUNUSDT' AND market = 'FUTURES' AND exchange = 'MEXC';

ALTER TABLE classification_rules ALTER COLUMN exchange SET NOT NULL;
ALTER TABLE classification_rules
    ADD CONSTRAINT uq_rule_tier UNIQUE (user_id, exchange, market, symbol, tier_no);
