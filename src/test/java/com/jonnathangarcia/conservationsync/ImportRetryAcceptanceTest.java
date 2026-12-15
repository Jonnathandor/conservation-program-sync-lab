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
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WithMockUser(roles = "DEMO_USER")
@SpringBootTest(properties = "meadowline.demo.password=synthetic-test-password")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ImportRetryAcceptanceTest {
    private static final String HEADERS = "source_id,region_code,status,area_hectares,source_updated_at\n";
    private static final String TIMESTAMP = "2026-08-05T14:00:00Z";

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void recordsAnExplicitRetryInBothDirectionsWithoutChangingTheOriginalReceipt() throws Exception {
        var csv = HEADERS + "SYN-RETRY-PASS,MB,ACTIVE,10," + TIMESTAMP + "\n"
                + "SYN-RETRY-FIX,MB,ACTIVE,15,bad-date\n";
        String original = upload(csv);
        String correctedCsv = csv.replace("bad-date", TIMESTAMP);
        String corrected = mvc.perform(request(correctedCsv).param("retryOf", id(original)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.unchanged").value(1))
                .andExpect(jsonPath("$.rejected").value(0))
                .andReturn().getResponse().getHeader("Location");

        mvc.perform(get(original + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retries.length()").value(1))
                .andExpect(jsonPath("$.retries[0].id").value(id(corrected)))
                .andExpect(jsonPath("$.retries[0].result.rejected").value(0));
        mvc.perform(get(corrected + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retryOf.id").value(id(original)))
                .andExpect(jsonPath("$.retries").isEmpty());
        mvc.perform(get(original + "/rejections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].rowNumber").value(3));

        String independent = upload(correctedCsv);
        mvc.perform(get(independent + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retryOf").isEmpty())
                .andExpect(jsonPath("$.retries").isEmpty());
        mvc.perform(get(original + "/retries"))
                .andExpect(jsonPath("$.retries.length()").value(1));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM program_record WHERE source_id IN ('SYN-RETRY-PASS', 'SYN-RETRY-FIX')
                """, Long.class)).isEqualTo(2);
    }

    @Test
    void rejectedRetriesKeepTheirOwnRowsAndLinkToTheReceiptSelectedForRetry() throws Exception {
        String csv = HEADERS + "SYN-RETRY-CHAIN,MB,ACTIVE,15,bad-date\n";
        String root = upload(csv);
        String retry = mvc.perform(request(csv).param("retryOf", id(root)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.rejected").value(1))
                .andReturn().getResponse().getHeader("Location");
        String next = mvc.perform(request(csv.replace("bad-date", TIMESTAMP)).param("retryOf", id(retry)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        mvc.perform(get(retry + "/rejections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].field").value("source_updated_at"));
        mvc.perform(get(root + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retries.length()").value(1))
                .andExpect(jsonPath("$.retries[0].id").value(id(retry)));
        mvc.perform(get(next + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retryOf.id").value(id(retry)));
    }

    @Test
    void invalidRetriesDoNotWriteReceiptsOrDataAndHistoryRequiresSignIn() throws Exception {
        String parent = upload(HEADERS + "SYN-RETRY-INVALID,MB,ACTIVE,15,bad-date\n");
        String clean = upload(HEADERS);
        Long before = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        String valid = HEADERS + "SYN-RETRY-MUST-NOT-BE-WRITTEN,MB,ACTIVE,15," + TIMESTAMP + "\n";
        mvc.perform(request(valid).param("retryOf", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("IMPORT_RECEIPT_NOT_FOUND"));
        mvc.perform(request(valid).param("retryOf", id(clean)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RETRY_RECEIPT_HAS_NO_REJECTIONS"));
        mvc.perform(request(valid).param("retryOf", "invalid-uuid"))
                .andExpect(status().isBadRequest());
        mvc.perform(request("bad_header\n").param("retryOf", id(parent)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CSV_HEADERS"));
        mvc.perform(get(parent + "/retries").with(anonymous()))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(parent + "/retries").param("offset", "-1"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/imports/" + UUID.randomUUID() + "/retries"))
                .andExpect(status().isNotFound());
        mvc.perform(get(parent + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retries").isEmpty());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM program_record WHERE source_id = 'SYN-RETRY-MUST-NOT-BE-WRITTEN'
                """, Long.class)).isZero();
    }

    @Test
    void followUpHistoryListsOnlyDirectRetriesAndPaginatesNewestFirst() throws Exception {
        String parent = upload(HEADERS + "SYN-RETRY-PAGING,MB,ACTIVE,15,bad-date\n");
        String first = null;
        String latest = null;
        for (int i = 0; i < 21; i++) {
            latest = mvc.perform(request(HEADERS).param("retryOf", id(parent)))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getHeader("Location");
            if (i == 0) {
                first = latest;
            }
        }
        mvc.perform(get(parent + "/retries"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retries.length()").value(20))
                .andExpect(jsonPath("$.retries[0].id").value(id(latest)))
                .andExpect(jsonPath("$.hasMore").value(true));
        mvc.perform(get(parent + "/retries").param("offset", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retries.length()").value(1))
                .andExpect(jsonPath("$.retries[0].id").value(id(first)))
                .andExpect(jsonPath("$.hasMore").value(false));
        // Empty retries can be linked but do not resolve the prior rejection.
        mvc.perform(get(parent + "/rejections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(1));
    }

    @Test
    void failedAttemptIdIsNotACompletedRetryTarget() throws Exception {
        var beforeIds = new java.util.HashSet<>(jdbc.queryForList("SELECT id FROM import_failed_attempt", UUID.class));
        mvc.perform(request("bad_header\nSYNTHETIC_ONLY\n")).andExpect(status().isBadRequest());
        var afterIds = new java.util.HashSet<>(jdbc.queryForList("SELECT id FROM import_failed_attempt", UUID.class));
        afterIds.removeAll(beforeIds);
        assertThat(afterIds).hasSize(1);
        String failedId = afterIds.iterator().next().toString();

        long canonicalBefore = jdbc.queryForObject("SELECT COUNT(*) FROM program_record", Long.class);
        long quarantineBefore = jdbc.queryForObject("SELECT COUNT(*) FROM program_record_quarantine", Long.class);
        long receiptsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        long failuresBefore = jdbc.queryForObject("SELECT COUNT(*) FROM import_failed_attempt", Long.class);
        String valid = HEADERS + "SYN-FAILED-RETRY,MB,ACTIVE,15," + TIMESTAMP + "\n";
        mvc.perform(request(valid).param("retryOf", failedId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("IMPORT_RECEIPT_NOT_FOUND"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record", Long.class)).isEqualTo(canonicalBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record_quarantine", Long.class))
                .isEqualTo(quarantineBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(receiptsBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_failed_attempt", Long.class))
                .isEqualTo(failuresBefore);
    }

    private String upload(String csv) throws Exception {
        return mvc.perform(request(csv)).andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
    }

    private MockMultipartHttpServletRequestBuilder request(String csv) {
        var request = multipart("/api/imports")
                .file(new MockMultipartFile("file", "synthetic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)));
        request.with(csrf());
        return request;
    }

    private String id(String location) {
        return location.substring("/api/imports/".length());
    }
}
