-- Recovery records ABORT before rolling back, so a slow coordinator cannot commit the same transfer afterwards.
ALTER TABLE twophase_decision
    ADD COLUMN decision VARCHAR(8) NOT NULL DEFAULT 'COMMIT',
    ADD CONSTRAINT chk_twophase_decision CHECK (decision IN ('COMMIT', 'ABORT'));
