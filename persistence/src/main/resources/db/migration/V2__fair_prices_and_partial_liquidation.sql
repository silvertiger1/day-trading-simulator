-- Which version of the margin and valuation rules an account trades under. Version 1 valued positions at the last trade
-- and closed them whole. Results can only be reproduced by the rules that made them.
ALTER TABLE account ADD COLUMN rules_version integer NOT NULL DEFAULT 1;
ALTER TABLE account ALTER COLUMN rules_version DROP DEFAULT;

ALTER TABLE account ADD COLUMN margin_reserved_cents bigint NOT NULL DEFAULT 0;

-- Settings per instrument. Zero only on accounts from version 1, which never used them.
ALTER TABLE session ADD COLUMN liquidation_buffer_cents bigint NOT NULL DEFAULT 0;
ALTER TABLE session ADD COLUMN mark_max_spread_ticks bigint NOT NULL DEFAULT 0;
ALTER TABLE session ADD COLUMN mark_hold_nanos bigint NOT NULL DEFAULT 0;
ALTER TABLE session ALTER COLUMN liquidation_buffer_cents DROP DEFAULT;
ALTER TABLE session ALTER COLUMN mark_max_spread_ticks DROP DEFAULT;
ALTER TABLE session ALTER COLUMN mark_hold_nanos DROP DEFAULT;

-- What each margin call was based on. Null on calls from version 1. The price is in half ticks: twice the price in ticks.
ALTER TABLE margin_call ADD COLUMN close_qty bigint;
ALTER TABLE margin_call ADD COLUMN mark_half_ticks bigint;
ALTER TABLE margin_call ADD COLUMN mark_basis text CHECK (mark_basis IN ('MID', 'CLOSING_PRICE'));
