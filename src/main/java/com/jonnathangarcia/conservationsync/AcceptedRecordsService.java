package com.jonnathangarcia.conservationsync;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AcceptedRecordsService {
    private static final int PAGE_SIZE = 20;

    private final JdbcTemplate jdbc;

    public AcceptedRecordsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public RecordPage list(int offset, String exactId) {
        List<AcceptedRecord> rows = exactId.isEmpty()
                ? jdbc.query("""
                        SELECT source_id, region_code, status, area_hectares, source_updated_at
                        FROM program_record ORDER BY source_id LIMIT ? OFFSET ?
                        """, this::mapRecord, PAGE_SIZE + 1, offset)
                : jdbc.query("""
                        SELECT source_id, region_code, status, area_hectares, source_updated_at
                        FROM program_record WHERE source_id = ? ORDER BY source_id LIMIT ? OFFSET ?
                        """, this::mapRecord, exactId, PAGE_SIZE + 1, offset);
        return new RecordPage(rows.stream().limit(PAGE_SIZE).toList(), rows.size() > PAGE_SIZE);
    }

    private AcceptedRecord mapRecord(ResultSet row, int rowNumber) throws SQLException {
        return new AcceptedRecord(row.getString("source_id"), row.getString("region_code"), row.getString("status"),
                row.getBigDecimal("area_hectares"), row.getObject("source_updated_at", OffsetDateTime.class));
    }

    public record AcceptedRecord(String sourceId, String regionCode, String status, BigDecimal areaHectares,
                                 OffsetDateTime sourceUpdatedAt) { }

    public record RecordPage(List<AcceptedRecord> records, boolean hasMore) { }
}
