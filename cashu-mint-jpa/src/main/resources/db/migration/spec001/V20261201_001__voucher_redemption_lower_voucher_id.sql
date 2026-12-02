-- imani-support-agent ADR 0021: the voucher record reader matches a UUID-shaped voucher id in the
-- redemption ledger case-insensitively, with lower(voucher_id) = lower(?). The ledger keys rows by the
-- id in the signed secret exactly as written, and that keying backs the redemption cap, so it is left
-- alone. These expression indexes serve the case-insensitive read without touching any write.

CREATE INDEX IF NOT EXISTS ix_voucher_redemption_lower_voucher
    ON voucher_redemption (lower(voucher_id));

CREATE INDEX IF NOT EXISTS ix_voucher_redemption_claim_lower_voucher
    ON voucher_redemption_claim (lower(voucher_id));
