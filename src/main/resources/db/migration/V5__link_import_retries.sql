ALTER TABLE import_receipt
    ADD COLUMN retry_of_receipt_id UUID REFERENCES import_receipt(id),
    ADD CONSTRAINT import_receipt_not_own_retry CHECK (retry_of_receipt_id <> id);

CREATE INDEX import_receipt_retry_history_idx
    ON import_receipt (retry_of_receipt_id, completed_at DESC, id DESC)
    WHERE retry_of_receipt_id IS NOT NULL;
