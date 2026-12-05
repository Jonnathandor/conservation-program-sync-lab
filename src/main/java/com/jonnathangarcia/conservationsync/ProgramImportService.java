package com.jonnathangarcia.conservationsync;

import java.math.BigDecimal;
import java.time.format.DateTimeParseException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgramImportService {

    private static final Set<String> SUPPORTED_STATUSES = Set.of("PLANNED", "ACTIVE", "COMPLETED");

    private final JdbcTemplate jdbcTemplate;

    public ProgramImportService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public ImportResult importCsvRows(List<ProgramCsvRow> rows, UUID receiptId) {
        int created = 0;
        int updated = 0;
        int unchanged = 0;
        int rejected = 0;
        long rowNumber = 1; // Header counts as the first logical CSV record.

        for (var row : rows) {
            rowNumber++;
            final BigDecimal area;
            try {
                area = new BigDecimal(row.areaHectares());
            } catch (NumberFormatException exception) {
                quarantine(row, "Invalid area_hectares: " + row.areaHectares(),
                        receiptId, rowNumber, "area_hectares");
                rejected++;
                continue;
            }

            final OffsetDateTime timestamp;
            try {
                timestamp = OffsetDateTime.parse(row.sourceUpdatedAt());
            } catch (DateTimeParseException exception) {
                quarantine(row, "Invalid source_updated_at: " + row.sourceUpdatedAt(),
                        receiptId, rowNumber, "source_updated_at");
                rejected++;
                continue;
            }

            if (!validStatus(row.status())) {
                quarantine(new ProgramCsvRow(row.sourceId(), row.regionCode(), row.status(),
                                area.toPlainString(), timestamp.toString()),
                        "Unsupported status: " + row.status(), receiptId, rowNumber, "status");
                rejected++;
                continue;
            }

            switch (saveRecord(new ProgramRecordInput(
                    row.sourceId(), row.regionCode(), row.status(), area, timestamp))) {
                case CREATED -> created++;
                case UPDATED -> updated++;
                case UNCHANGED -> unchanged++;
            }
        }

        return new ImportResult(rows.size(), created, updated, unchanged, rejected);
    }

    @Transactional
    public ImportResult importRows(List<ProgramRecordInput> rows) {
        int created = 0;
        int updated = 0;
        int unchanged = 0;
        int rejected = 0;

        for (var row : rows) {
            if (!validStatus(row.status())) {
                quarantine(new ProgramCsvRow(row.sourceId(), row.regionCode(), row.status(),
                                row.areaHectares() == null ? null : row.areaHectares().toPlainString(),
                                row.sourceUpdatedAt() == null ? null : row.sourceUpdatedAt().toString()),
                        "Unsupported status: " + row.status(), null, null, null);
                rejected++;
                continue;
            }

            switch (saveRecord(row)) {
                case CREATED -> created++;
                case UPDATED -> updated++;
                case UNCHANGED -> unchanged++;
            }
        }

        return new ImportResult(rows.size(), created, updated, unchanged, rejected);
    }

    private boolean validStatus(String status) {
        return status != null && SUPPORTED_STATUSES.contains(status);
    }

    private enum WriteOutcome { CREATED, UPDATED, UNCHANGED }

    private WriteOutcome saveRecord(ProgramRecordInput row) {
        int insertedRows = jdbcTemplate.update("""
                INSERT INTO program_record (
                    source_id, region_code, status, area_hectares, source_updated_at
                )
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (source_id) DO NOTHING
                """,
                row.sourceId(), row.regionCode(), row.status(), row.areaHectares(), row.sourceUpdatedAt());

        if (insertedRows == 1) {
            return WriteOutcome.CREATED;
        }

        int updatedRows = jdbcTemplate.update("""
                UPDATE program_record
                SET region_code = ?, status = ?, area_hectares = ?, source_updated_at = ?
                WHERE source_id = ? AND source_updated_at < ?
                """,
                row.regionCode(), row.status(), row.areaHectares(), row.sourceUpdatedAt(),
                row.sourceId(), row.sourceUpdatedAt());
        return updatedRows == 1 ? WriteOutcome.UPDATED : WriteOutcome.UNCHANGED;
    }

    private void quarantine(ProgramCsvRow row, String reason, UUID receiptId, Long rowNumber, String field) {
        jdbcTemplate.update("""
                INSERT INTO program_record_quarantine (
                    source_id, region_code, status, area_hectares, source_updated_at, rejection_reason,
                    receipt_id, csv_row_number, failed_field
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                row.sourceId(), row.regionCode(), row.status(), row.areaHectares(), row.sourceUpdatedAt(),
                reason, receiptId, rowNumber, field);
    }
}
