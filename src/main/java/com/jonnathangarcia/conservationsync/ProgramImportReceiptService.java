package com.jonnathangarcia.conservationsync;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgramImportReceiptService {
    private final ProgramImportService importService;
    private final JdbcTemplate jdbcTemplate;

    public ProgramImportReceiptService(ProgramImportService importService, JdbcTemplate jdbcTemplate) {
        this.importService = importService;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public ImportReceipt importAndRecord(List<ProgramCsvRow> rows) {
        // V4's deferred foreign key lets quarantine rows reference the receipt inserted below.
        // Receipt, quarantine and canonical record writes all commit or roll back together.
        UUID receiptId = UUID.randomUUID();
        var result = importService.importCsvRows(rows, receiptId);
        return jdbcTemplate.queryForObject("""
                INSERT INTO import_receipt (id, received, created, updated, unchanged, rejected)
                VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id, completed_at, received, created, updated, unchanged, rejected
                """,
                this::mapReceipt,
                receiptId, result.received(), result.created(), result.updated(),
                result.unchanged(), result.rejected());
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

    public record RejectedRow(long rowNumber, String field, String reason) { }

    public record RejectionPage(List<RejectedRow> rows, boolean hasMore) { }

    public record HistoryPage(List<ImportReceipt> receipts, boolean hasMore) { }

    private ImportReceipt mapReceipt(ResultSet row, int rowNumber) throws SQLException {
        return new ImportReceipt(
                row.getObject("id", UUID.class),
                row.getObject("completed_at", OffsetDateTime.class),
                new ImportResult(row.getInt("received"), row.getInt("created"),
                        row.getInt("updated"), row.getInt("unchanged"), row.getInt("rejected")));
    }
}
