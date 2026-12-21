package com.jonnathangarcia.conservationsync;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgramImportReceiptService {
    private final ProgramImportService importService;
    private final JdbcTemplate jdbcTemplate;
    private final ProgramImportAttemptService attemptService;

    public ProgramImportReceiptService(ProgramImportService importService, JdbcTemplate jdbcTemplate, ProgramImportAttemptService attemptService) {
        this.importService = importService;
        this.jdbcTemplate = jdbcTemplate;
        this.attemptService = attemptService;
    }

    @Transactional
    public ImportReceipt importAndRecord(List<ProgramCsvRow> rows, UUID retryOf) {
        if (retryOf != null) {
            var prior = findById(retryOf).orElseThrow(RetryReceiptNotFoundException::new);
            if (prior.result().rejected() == 0) {
                throw new RetryReceiptHasNoRejectionsException();
            }
        }

        // V4's deferred foreign key lets quarantine rows reference the receipt inserted below.
        // Receipt, quarantine and canonical record writes all commit or roll back together.
        UUID receiptId = UUID.randomUUID();
        var result = importService.importCsvRows(rows, receiptId);
        return jdbcTemplate.queryForObject("""
                INSERT INTO import_receipt (id, received, created, updated, unchanged, rejected, retry_of_receipt_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id, completed_at, received, created, updated, unchanged, rejected
                """,
                this::mapReceipt,
                receiptId, result.received(), result.created(), result.updated(),
                result.unchanged(), result.rejected(), retryOf);
    }

    @Transactional(readOnly = true)
    public Optional<ImportReceipt> findById(UUID id) {
        return jdbcTemplate.query("""
                SELECT id, completed_at, received, created, updated, unchanged, rejected
                FROM import_receipt WHERE id = ?
                """, this::mapReceipt, id).stream().findFirst();
    }

    @Transactional(readOnly = true)
    public HistoryPage history(int offset) {
        var receipts = jdbcTemplate.query("""
                SELECT id, completed_at, received, created, updated, unchanged, rejected
                FROM import_receipt ORDER BY completed_at DESC, id DESC LIMIT 21 OFFSET ?
                """, this::mapReceipt, offset);
        return new HistoryPage(receipts.stream().limit(20).toList(), receipts.size() > 20);
    }

    @Transactional(readOnly = true)
    public Optional<RejectionPage> rejections(UUID id, long afterRow) {
        return findById(id).map(receipt -> {
            var rows = jdbcTemplate.query("""
                    SELECT csv_row_number, failed_field
                    FROM program_record_quarantine
                    WHERE receipt_id = ? AND csv_row_number > ?
                    ORDER BY csv_row_number LIMIT 21
                    """, (row, number) -> {
                String field = row.getString("failed_field");
                return new RejectedRow(row.getLong("csv_row_number"), field, switch (field) {
                    case "status" -> "Use PLANNED, ACTIVE, or COMPLETED.";
                    case "area_hectares" -> "Enter a decimal number, such as 15.00.";
                    case "source_updated_at" -> "Enter a date and time with a time-zone offset, such as 2026-08-05T14:00:00Z.";
                    default -> throw new IllegalStateException("Unknown rejection field");
                });
            }, id, afterRow);
            return new RejectionPage(rows.stream().limit(20).toList(), rows.size() > 20);
        });
    }

    @Transactional(readOnly = true)
    public Optional<RetryHistory> retries(UUID id, int offset) {
        return jdbcTemplate.query("""
                SELECT r.id, p.id AS prior_id, p.completed_at, p.received, p.created,
                       p.updated, p.unchanged, p.rejected
                FROM import_receipt r LEFT JOIN import_receipt p ON p.id = r.retry_of_receipt_id
                WHERE r.id = ?
                """, (row, number) -> new ReceiptRetrySource(
                row.getObject("prior_id", UUID.class) == null ? null : mapReceiptFields(row, "prior_id")), id)
                .stream().findFirst().map(source -> {
                    var followUps = jdbcTemplate.query("""
                            SELECT id, completed_at, received, created, updated, unchanged, rejected
                            FROM import_receipt WHERE retry_of_receipt_id = ?
                            ORDER BY completed_at DESC, id DESC LIMIT 21 OFFSET ?
                            """, this::mapReceipt, id, offset);
                    return new RetryHistory(source.prior(), followUps.stream().limit(20).toList(), followUps.size() > 20);
                });
    }

    private record ReceiptRetrySource(ImportReceipt prior) { }

    public record RetryHistory(ImportReceipt retryOf, List<ImportReceipt> retries, boolean hasMore) { }

    static class RetryReceiptNotFoundException extends RuntimeException { }

    static class RetryReceiptHasNoRejectionsException extends RuntimeException { }

    public record RejectedRow(long rowNumber, String field, String reason) { }

    public record RejectionPage(List<RejectedRow> rows, boolean hasMore) { }

    public record HistoryPage(List<ImportReceipt> receipts, boolean hasMore) { }

    private ImportReceipt mapReceipt(ResultSet row, int rowNumber) throws SQLException {
        return mapReceiptFields(row, "id");
    }

    private ImportReceipt mapReceiptFields(ResultSet row, String idColumn) throws SQLException {
        return new ImportReceipt(
                row.getObject(idColumn, UUID.class),
                row.getObject("completed_at", OffsetDateTime.class),
                new ImportResult(row.getInt("received"), row.getInt("created"),
                        row.getInt("updated"), row.getInt("unchanged"), row.getInt("rejected")));
    }

    // The claim lock, import writes, receipt, and completion share one transaction.
    @Transactional
    public ImportReceipt importAndRecordClaimed(List<ProgramCsvRow> rows, UUID retryOf, UUID attemptId,
            String fingerprint, UUID claimToken, long claimGeneration) {
        attemptService.lockClaim(attemptId, claimToken, claimGeneration);
        var context = jdbcTemplate.queryForMap(
                "SELECT input_fingerprint, retry_of_receipt_id FROM import_attempt WHERE id = ?", attemptId);
        if (!Objects.equals(fingerprint, context.get("input_fingerprint"))
                || !Objects.equals(retryOf, context.get("retry_of_receipt_id"))) {
            throw new IllegalStateException("Import attempt context does not match");
        }
        var receipt = importAndRecord(rows, retryOf);
        int updated = jdbcTemplate.update(
                "UPDATE import_attempt SET state = 'SUCCEEDED', receipt_id = ?, updated_at = clock_timestamp() WHERE id = ? AND state = 'RUNNING' AND claim_token = ? AND claim_generation = ?",
                receipt.id(), attemptId, claimToken, claimGeneration);
        if (updated != 1) {
            throw new IllegalStateException("Import attempt claim is no longer valid");
        }
        return receipt;
    }

}