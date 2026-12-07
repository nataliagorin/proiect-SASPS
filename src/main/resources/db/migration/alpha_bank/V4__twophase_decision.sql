-- Coordinator log of the two-phase commit variant (V4), kept in Alpha Bank.
-- Presumed abort: a prepared transfer is committed only if its key is here.
CREATE TABLE twophase_decision
(
    idempotency_key VARCHAR(128) PRIMARY KEY,
    decided_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);
