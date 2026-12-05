ALTER TABLE program_record_quarantine
    ADD COLUMN receipt_id UUID REFERENCES import_receipt(id) DEFERRABLE INITIALLY DEFERRED,
    ADD COLUMN csv_row_number BIGINT,
    ADD COLUMN failed_field TEXT,
    ADD CONSTRAINT quarantine_receipt_row_metadata CHECK (
        (receipt_id IS NULL AND csv_row_number IS NULL AND failed_field IS NULL)
        OR (receipt_id IS NOT NULL AND csv_row_number IS NOT NULL AND csv_row_number >= 2
            AND failed_field IS NOT NULL AND failed_field IN ('status', 'area_hectares', 'source_updated_at'))
    );

CREATE UNIQUE INDEX quarantine_receipt_csv_row_idx
    ON program_record_quarantine (receipt_id, csv_row_number)
    WHERE receipt_id IS NOT NULL;
