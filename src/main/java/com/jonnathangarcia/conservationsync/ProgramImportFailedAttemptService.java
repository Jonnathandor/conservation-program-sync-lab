package com.jonnathangarcia.conservationsync;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgramImportFailedAttemptService {
    private static final String ERROR_CODE = "INVALID_CSV_HEADERS";
    private static final String GUIDANCE = "Use a CSV with exactly the required header names. " +
        "Check missing, blank, duplicate, extra, or incorrectly cased headers, then upload again.";
    private final JdbcTemplate jdbcTemplate;

    public ProgramImportFailedAttemptService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public void recordInvalidHeaders() {
        jdbcTemplate.update("INSERT INTO import_failed_attempt (id, error_code, guidance) VALUES (?, ?, ?)",
                UUID.randomUUID(), ERROR_CODE, GUIDANCE);
    }

    @Transactional(readOnly = true)
    public HistoryPage history(int offset) {
        var attempts = jdbcTemplate.query(
                "SELECT id, failed_at, error_code, guidance FROM import_failed_attempt " +
                        "ORDER BY failed_at DESC, id DESC LIMIT 21 OFFSET ?",
                (row, rowNumber) -> new FailedAttempt(
                        row.getObject("id", UUID.class),
                        "FAILED",
                        row.getObject("failed_at", OffsetDateTime.class),
                        row.getString("error_code"),
                        row.getString("guidance")),
                offset);
        return new HistoryPage(attempts.stream().limit(20).toList(), attempts.size() > 20);
    }

    public record FailedAttempt(UUID id, String status, OffsetDateTime failedAt, String errorCode, String guidance) {
    }

    public record HistoryPage(List<FailedAttempt> attempts, boolean hasMore) {
    }
}