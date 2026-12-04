ALTER TABLE merchant
    DROP CONSTRAINT chk_merchant_status;

ALTER TABLE merchant
    ADD CONSTRAINT chk_merchant_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'ARCHIVED'));
