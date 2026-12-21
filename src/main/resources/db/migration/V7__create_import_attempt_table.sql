CREATE TABLE import_attempt (
    id UUID PRIMARY KEY,
    input_fingerprint TEXT NOT NULL CHECK (length(input_fingerprint) > 0),
    retry_of_receipt_id UUID REFERENCES import_receipt(id),
    state TEXT NOT NULL CHECK (state IN ('RUNNING', 'STALLED', 'SUCCEEDED')),
    claim_token UUID NOT NULL,
    claim_generation BIGINT NOT NULL DEFAULT 1 CHECK (claim_generation > 0),
    lease_expires_at TIMESTAMPTZ NOT NULL,
    receipt_id UUID UNIQUE REFERENCES import_receipt(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT import_attempt_success_receipt CHECK (
        (state = 'SUCCEEDED') = (receipt_id IS NOT NULL)

    )
);