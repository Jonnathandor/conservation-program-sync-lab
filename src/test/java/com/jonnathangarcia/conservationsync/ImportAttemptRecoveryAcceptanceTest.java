package com.jonnathangarcia.conservationsync;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.anonymous;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WithMockUser(roles = "DEMO_USER")
@SpringBootTest(properties = "meadowline.demo.password=synthetic-test-password")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ImportAttemptRecoveryAcceptanceTest {
    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ProgramImportAttemptService attempts;

    @Test
    void replaysCommittedAttemptAfterLostResponseWithoutNewWrites() throws Exception {
        String attemptId = UUID.randomUUID().toString();
        String sourceId = "SYN-ATTEMPT-" + UUID.randomUUID();
        String csv = "source_id,region_code,status,area_hectares,source_updated_at\n" + sourceId
                + ",MB,ACTIVE,10,2026-08-05T14:00:00Z\n";
        Long receiptsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);

        // The server commits, but the client does not receive this response.
        var committed = mvc.perform(request(csv, attemptId)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(1)).andReturn().getResponse();
        Long receiptsAfterCommit = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        Long recordsAfterCommit = jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?",
                Long.class, sourceId);
        String rowVersionAfterCommit = jdbc.queryForObject("SELECT xmin::text FROM program_record WHERE source_id = ?",
                String.class, sourceId);
        assertThat(receiptsAfterCommit).isEqualTo(receiptsBefore + 1);
        assertThat(recordsAfterCommit).isEqualTo(1L);
        for (int retry = 0; retry < 2; retry++) {
            var replay = mvc.perform(request(csv, attemptId)).andExpect(status().isCreated()).andReturn()
                    .getResponse();
            assertThat(committed.getHeader("Location")).isNotBlank();
            assertThat(replay.getHeader("Location")).isEqualTo(committed.getHeader("Location"));
            assertThat(replay.getContentAsString()).isEqualTo(committed.getContentAsString());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class))
                    .isEqualTo(receiptsAfterCommit);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, sourceId))
                    .isEqualTo(recordsAfterCommit);
            assertThat(jdbc.queryForObject("SELECT xmin::text FROM program_record WHERE source_id = ?", String.class,
                    sourceId)).isEqualTo(rowVersionAfterCommit);
        }
    }

    @Test
    void rejectsChangedBytesAndRetryContext() throws Exception {
        String id = UUID.randomUUID().toString();
        String csv = validCsv();
        mvc.perform(request(csv, id)).andExpect(status().isCreated());
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        mvc.perform(request(csv + "\n", id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTEMPT_CONFLICT"));
        mvc.perform(request(csv, id).param("retryOf", UUID.randomUUID().toString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTEMPT_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(count);
    }

    @Test
    void missingRetryReceiptReturnsNotFoundForNewAttempt() throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(request(validCsv(), id.toString()).param("retryOf", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("IMPORT_RECEIPT_NOT_FOUND"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_attempt WHERE id = ?", Long.class, id)).isZero();
    }

    @Test
    void replaysAttemptBoundToRetryReceipt() throws Exception {
        String csv = validCsv();
        String invalid = csv.replace("2026-08-05T14:00:00Z", "bad-date");
        String prior = mvc.perform(request(invalid, null)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.rejected").value(1)).andReturn().getResponse().getHeader("Location");
        String retryId = prior.substring(prior.lastIndexOf('/') + 1);
        UUID attemptId = UUID.randomUUID();
        var first = mvc.perform(request(csv, attemptId.toString()).param("retryOf", retryId))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var replay = mvc.perform(request(csv, attemptId.toString()).param("retryOf", retryId))
                .andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(replay.getHeader("Location")).isEqualTo(first.getHeader("Location"));
        assertThat(replay.getContentAsString()).isEqualTo(first.getContentAsString());
        assertThat(jdbc.queryForObject("SELECT retry_of_receipt_id FROM import_attempt WHERE id = ?", UUID.class,
                attemptId)).isEqualTo(UUID.fromString(retryId));
    }

    @Test
    void reportsLiveClaimAndReclaimsExpiredClaim() throws Exception {
        UUID id = UUID.randomUUID();
        String csv = validCsv();
        String hash = ProgramImportFingerprint
                .sha256(new java.io.ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
        attempts.reserve(id, hash, null, java.time.Duration.ofMinutes(5));
        mvc.perform(request(csv, id.toString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ATTEMPT_IN_PROGRESS"));
        jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                id);
        mvc.perform(request(csv, id.toString())).andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT claim_generation FROM import_attempt WHERE id = ?", Long.class, id))
                .isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void releasesClaimWhenParsingFails() throws Exception {
        UUID id = UUID.randomUUID();
        String csv = "wrong_header\nvalue\n";
        mvc.perform(request(csv, id.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"));
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                .isEqualTo("STALLED");
        mvc.perform(request(csv, id.toString())).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"));
        assertThat(jdbc.queryForObject("SELECT claim_generation FROM import_attempt WHERE id = ?", Long.class, id))
                .isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                .isEqualTo("STALLED");
    }

    @Test
    void uploadsWithoutAttemptIdStillCreateNewReceipts() throws Exception {
        String csv = validCsv();
        var first = mvc.perform(request(csv, null)).andExpect(status().isCreated()).andReturn().getResponse();
        var second = mvc.perform(request(csv, null)).andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(second.getHeader("Location")).isNotEqualTo(first.getHeader("Location"));
    }

    @Test
    void attemptStatusReportsLiveExpiredAndStalledWithoutMutation() throws Exception {
        UUID id = UUID.randomUUID();
        var claim = attempts.reserve(id, "status-test-fingerprint", null, java.time.Duration.ofMinutes(5));
        String before = jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?",
                String.class, id);
        var body = mvc.perform(get("/api/imports/attempts/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RUNNING")).andExpect(jsonPath("$.reclaimable").value(false))
                .andExpect(jsonPath("$.receiptUri").doesNotExist()).andReturn().getResponse().getContentAsString();
        assertThat(com.jayway.jsonpath.JsonPath.parse(body).read("$", java.util.Map.class).size()).isEqualTo(3);
        assertThat(body).doesNotContain("status-test-fingerprint", claim.claimToken().toString());
        assertThat(
                jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class, id))
                .isEqualTo(before);
        jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                id);
        before = jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class,
                id);
        mvc.perform(get("/api/imports/attempts/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("RUNNING")).andExpect(jsonPath("$.reclaimable").value(true))
                .andExpect(jsonPath("$.receiptUri").doesNotExist());
        assertThat(
                jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class, id))
                .isEqualTo(before);
        attempts.releaseClaim(id, claim.claimToken(), claim.claimGeneration());
        before = jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class,
                id);
        mvc.perform(get("/api/imports/attempts/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("STALLED")).andExpect(jsonPath("$.reclaimable").value(true))
                .andExpect(jsonPath("$.receiptUri").doesNotExist());
        assertThat(
                jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class, id))
                .isEqualTo(before);
    }

    @Test
    void attemptStatusReportsCompletedReceiptAndUnknownId() throws Exception {
        UUID id = UUID.randomUUID();
        var response = mvc.perform(request(validCsv(), id.toString())).andExpect(status().isCreated()).andReturn()
                .getResponse();
        String before = jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?",
                String.class, id);
        var body = mvc.perform(get("/api/imports/attempts/{id}", id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SUCCEEDED")).andExpect(jsonPath("$.reclaimable").value(false))
                .andExpect(jsonPath("$.receiptUri").value(response.getHeader("Location"))).andReturn().getResponse()
                .getContentAsString();
        assertThat(com.jayway.jsonpath.JsonPath.parse(body).read("$", java.util.Map.class).size()).isEqualTo(3);
        assertThat(
                jdbc.queryForObject("SELECT row_to_json(t)::text FROM import_attempt t WHERE id = ?", String.class, id))
                .isEqualTo(before);
        mvc.perform(get("/api/imports/attempts/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void attemptStatusRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/imports/attempts/{id}", UUID.randomUUID()).with(anonymous()))
                .andExpect(status().isUnauthorized());
    }
    private String validCsv() {
        return "source_id,region_code,status,area_hectares,source_updated_at\n" + UUID.randomUUID()
                + ",MB,ACTIVE,10,2026-08-05T14:00:00Z\n";
    }

    private MockMultipartHttpServletRequestBuilder request(String csv, String attemptId) {
        var request = multipart("/api/imports")
                .file(new MockMultipartFile("file", "synthetic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)));
        if (attemptId != null)
            request.param("attemptId", attemptId);
        request.with(csrf());
        return request;

    }

}