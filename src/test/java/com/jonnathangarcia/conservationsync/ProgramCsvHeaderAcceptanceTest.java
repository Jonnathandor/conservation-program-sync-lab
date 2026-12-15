package com.jonnathangarcia.conservationsync;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@org.springframework.security.test.context.support.WithMockUser(username = "demo", roles = "DEMO_USER")
@SpringBootTest(properties = "meadowline.demo.password=synthetic-test-password")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ProgramCsvHeaderAcceptanceTest {
    private static final String HEADERS =
            "source_id,region_code,status,area_hectares,source_updated_at";
    private static final String ROWS = """
            SYN-HEADER-VALID-001,MB,ACTIVE,40.00,2026-08-05T14:00:00Z
            SYN-HEADER-BAD-TIME-001,SK,ACTIVE,15.00,bad-date
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    static Stream<Arguments> invalidFiles() {
        return Stream.of(
                Arguments.of("missing", "source_id,region_code,status,area_hectares\n" + ROWS),
                Arguments.of("duplicate replacing required name",
                        "source_id,region_code,status,area_hectares,source_id\n" + ROWS),
                Arguments.of("duplicate appended to complete header", HEADERS + ",source_id\n" + ROWS),
                Arguments.of("blank", "source_id,region_code,status,area_hectares,   \n" + ROWS),
                Arguments.of("extra", HEADERS + ",notes\n" + ROWS),
                Arguments.of("wrong case", HEADERS.replace("source_id", "SOURCE_ID") + "\n" + ROWS),
                Arguments.of("empty file", ""),
                Arguments.of("blank header line", "\n" + ROWS),
                Arguments.of("invalid header before broken row", "source_id\n\"unterminated"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidFiles")
    void invalidHeadersRejectFileAndOnlyRecordFailedAttempt(String category, String csv)
            throws Exception {
        long canonicalBefore = count("program_record");
        long quarantineBefore = count("program_record_quarantine");
        long receiptsBefore = count("import_receipt");
        long failedAttemptsBefore = count("import_failed_attempt");

        mockMvc.perform(multipart("/api/imports").file(file(csv)).with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"))
                .andExpect(jsonPath("$.message").value(
                        "CSV headers must contain source_id, region_code, status, area_hectares, "
                                + "and source_updated_at exactly once, in any order, with no blank or extra names."));

        assertThat(count("program_record")).isEqualTo(canonicalBefore);
        assertThat(count("program_record_quarantine")).isEqualTo(quarantineBefore);
        assertThat(count("import_receipt")).isEqualTo(receiptsBefore);
        assertThat(count("import_failed_attempt")).isEqualTo(failedAttemptsBefore + 1);
    }

    @Test
    void reorderedTrimmedHeadersStillMapValuesByName() throws Exception {
        long failedBefore = count("import_failed_attempt");
        var csv = """
                source_updated_at, status ,source_id,area_hectares,region_code
                2026-08-05T14:00:00Z,ACTIVE,SYN-HEADER-REORDERED-001,42.50,MB
                """;

        mockMvc.perform(multipart("/api/imports").file(file(csv)).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.received").value(1))
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.updated").value(0))
                .andExpect(jsonPath("$.unchanged").value(0))
                .andExpect(jsonPath("$.rejected").value(0));

        var record = jdbcTemplate.queryForMap("""
                SELECT region_code, status, area_hectares
                FROM program_record WHERE source_id = 'SYN-HEADER-REORDERED-001'
                """);
        assertThat(record).containsEntry("region_code", "MB").containsEntry("status", "ACTIVE");
        assertThat((java.math.BigDecimal) record.get("area_hectares"))
                .isEqualByComparingTo("42.50");
        assertThat(count("import_failed_attempt")).isEqualTo(failedBefore);
    }

    @Test
    void validHeaderOnlyFileKeepsExistingEmptyImportBehavior() throws Exception {
        long canonicalBefore = count("program_record");
        long quarantineBefore = count("program_record_quarantine");
        long failedBefore = count("import_failed_attempt");

        mockMvc.perform(multipart("/api/imports").file(file(HEADERS + "\n")).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.received").value(0))
                .andExpect(jsonPath("$.created").value(0))
                .andExpect(jsonPath("$.updated").value(0))
                .andExpect(jsonPath("$.unchanged").value(0))
                .andExpect(jsonPath("$.rejected").value(0));

        assertThat(count("program_record")).isEqualTo(canonicalBefore);
        assertThat(count("program_record_quarantine")).isEqualTo(quarantineBefore);
        assertThat(count("import_failed_attempt")).isEqualTo(failedBefore);
    }
    @Test
    void invalidHeaderUploadsCreateDistinctFailedHistoryEntries() throws Exception {
        var historyRequest = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/imports/failed-attempts");
        var beforeResult = mockMvc.perform(historyRequest).andExpect(status().isOk()).andReturn();
        var before = beforeResult.getResponse().getContentAsString();
        java.util.List<String> beforeIds = com.jayway.jsonpath.JsonPath.read(before, "$.attempts[*].id");

        String filename = "synthetic-filename.csv";
        String csv = "source_id,region_code,status,area_hectares\nSYN-PRIVATE-ROW,MB,ACTIVE,1.0\n";
        var invalid = new MockMultipartFile("file", filename, "text/csv", csv.getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/imports").file(invalid).with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"));
        var afterFirst = mockMvc.perform(historyRequest).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        java.util.List<String> afterFirstIds = com.jayway.jsonpath.JsonPath.read(afterFirst, "$.attempts[*].id");
        var firstNewIds = afterFirstIds.stream().filter(id -> !beforeIds.contains(id)).toList();
        assertThat(firstNewIds).hasSize(1);

        mockMvc.perform(multipart("/api/imports").file(invalid).with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"));

        var after = mockMvc.perform(historyRequest)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$.attempts[0].failedAt").isNotEmpty())
                .andExpect(jsonPath("$.attempts[0].errorCode").value("INVALID_CSV_HEADERS"))
                .andExpect(jsonPath("$.attempts[0].guidance").isNotEmpty())
                .andExpect(jsonPath("$.attempts[1].status").value("FAILED"))
                .andExpect(jsonPath("$.attempts[1].failedAt").isNotEmpty())
                .andExpect(jsonPath("$.attempts[1].errorCode").value("INVALID_CSV_HEADERS"))
                .andExpect(jsonPath("$.attempts[1].guidance").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        java.util.List<String> afterIds = com.jayway.jsonpath.JsonPath.read(after, "$.attempts[*].id");
        var secondNewIds = afterIds.stream().filter(id -> !afterFirstIds.contains(id)).toList();
        assertThat(secondNewIds).hasSize(1);
        String firstId = firstNewIds.get(0);
        String secondId = secondNewIds.get(0);
        assertThat(afterIds.subList(0, 2)).containsExactlyInAnyOrder(firstId, secondId);
        assertThat(firstId).isNotBlank().isNotEqualTo(secondId);
        assertThat(secondId).isNotBlank();
        assertThat(beforeIds).doesNotContain(firstId, secondId);
        java.time.OffsetDateTime.parse(com.jayway.jsonpath.JsonPath.read(after, "$.attempts[0].failedAt"));
        java.time.OffsetDateTime.parse(com.jayway.jsonpath.JsonPath.read(after, "$.attempts[1].failedAt"));
        assertThat(after).doesNotContain(csv, "SYN-PRIVATE-ROW", filename);
    }

    private MockMultipartFile file(String csv) {
        return new MockMultipartFile("file", "headers.csv", "text/csv",
                csv.getBytes(StandardCharsets.UTF_8));
    }

    private long count(String table) {
        // Called only with the fixed table names in this test, never request input.
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }
}
