CREATE TABLE import_failed_attempt (
    id UUID PRIMARY KEY,
    failed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    error_code TEXT NOT NULL,
    guidance TEXT NOT NULL
);

CREATE INDEX import_failed_attempt_history_idx
    ON import_failed_attempt (failed_at DESC, id DESC);
    