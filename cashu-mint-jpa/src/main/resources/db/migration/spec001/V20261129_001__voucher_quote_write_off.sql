-- imani-support-agent ADR 0019: an operator writes off a FUNDED voucher quote the customer never
-- claimed (FUNDED -> FAILED), or reinstates it (FAILED -> FUNDED). No money moves. This table is the
-- record of each change: the quote's Envers history does not see the conditional UPDATE.
--
-- Append-only. The latest row for a quote decides whether it is currently written off, and a
-- reinstate is accepted only when that row is a WRITE_OFF, so a FAILED set by anything else is never
-- turned back into an obligation by this path. No customer or merchant identity is stored: the actor
-- is the operator's own key.
--
-- No foreign key to voucher_quote on purpose: the record of who wrote off what must outlive any
-- later removal of the quote row, as an audit record does.

CREATE TABLE voucher_quote_write_off (
    id              BIGSERIAL                PRIMARY KEY,
    quote_id        VARCHAR(64)              NOT NULL,
    action          VARCHAR(16)              NOT NULL,
    actor           VARCHAR(128)             NOT NULL,
    reason          VARCHAR(500)             NOT NULL,
    unit            VARCHAR(16)              NOT NULL,
    charged_amount  BIGINT                   NOT NULL,
    at              TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
    CONSTRAINT voucher_quote_write_off_action_chk CHECK (action IN ('WRITE_OFF', 'REINSTATE'))
);

CREATE INDEX voucher_quote_write_off_quote_idx ON voucher_quote_write_off (quote_id, id DESC);
