package com.jonnathangarcia.conservationsync;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.anonymous;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WithMockUser(roles = "DEMO_USER")
@SpringBootTest(properties = {
        "meadowline.demo.password=synthetic-test-password", "meadowline.test.scope=accepted-records"
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class AcceptedRecordsAcceptanceTest {
    private static final String HEADERS = "source_id,region_code,status,area_hectares,source_updated_at\n";
    private static final String TIMESTAMP = "2026-08-05T14:00:00Z";
    private static final String SOURCE = "SYN-RECORDS-FIX";
    private static final String PATH = "/api/records";

    @Autowired MockMvc mvc;

    @Test
    void rejectedRecordAppearsOnceAfterCorrectionAndStaysUniqueOnReplay() throws Exception {
        String csv = HEADERS + "SYN-RECORDS-PASS,MB,ACTIVE,40," + TIMESTAMP + "\n"
                + SOURCE + ",SK,ACTIVE,15,bad-date\n";
        String prior = mvc.perform(multipart("/api/imports").file(file(csv)).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.rejected").value(1))
                .andReturn().getResponse().getHeader("Location");

        mvc.perform(get(PATH).param("sourceId", SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.records").isEmpty())
                .andExpect(jsonPath("$.hasMore").value(false));

        var corrected = file(csv.replace("bad-date", TIMESTAMP));
        mvc.perform(multipart("/api/imports").file(corrected)
                        .param("retryOf", prior.substring("/api/imports/".length())).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(1))
                .andExpect(jsonPath("$.unchanged").value(1))
                .andExpect(jsonPath("$.rejected").value(0));
        expectCurrentRecord();

        mvc.perform(multipart("/api/imports").file(corrected).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(0))
                .andExpect(jsonPath("$.unchanged").value(2));
        expectCurrentRecord();
        mvc.perform(get(PATH).param("sourceId", "SYN-RECORDS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.records").isEmpty());
        mvc.perform(get(PATH).param("sourceId", SOURCE.toLowerCase(Locale.ROOT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.records").isEmpty());
        mvc.perform(get(prior + "/rejections"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].rowNumber").value(3));
    }

    @Test
    void recordReadsRequireTheDemoRole() throws Exception {
        mvc.perform(get(PATH).with(anonymous())).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).with(user("other").roles("OTHER"))).andExpect(status().isForbidden());
    }

    @Test
    void pagesCurrentRecordsBySourceIdAndRejectsInvalidFilters() throws Exception {
        String csv = HEADERS + IntStream.range(0, 21)
                .mapToObj(i -> "000-RECORD-PAGE-%02d,MB,ACTIVE,12,%s%n".formatted(i, TIMESTAMP))
                .collect(Collectors.joining());
        mvc.perform(multipart("/api/imports").file(file(csv)).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.created").value(21));
        mvc.perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.records.length()").value(20))
                .andExpect(jsonPath("$.records[0].sourceId").value("000-RECORD-PAGE-00"))
                .andExpect(jsonPath("$.records[19].sourceId").value("000-RECORD-PAGE-19"))
                .andExpect(jsonPath("$.hasMore").value(true));
        mvc.perform(get(PATH).param("offset", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.records[0].sourceId").value("000-RECORD-PAGE-20"))
                .andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(get(PATH).param("offset", "-1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OFFSET"));
        mvc.perform(get(PATH).param("sourceId", "x".repeat(101)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SOURCE_ID"));
    }

    private void expectCurrentRecord() throws Exception {
        mvc.perform(get(PATH).param("sourceId", SOURCE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.records.length()").value(1))
                .andExpect(jsonPath("$.records[0].sourceId").value(SOURCE))
                .andExpect(jsonPath("$.records[0].regionCode").value("SK"))
                .andExpect(jsonPath("$.records[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.records[0].areaHectares").value(15.0))
                .andExpect(jsonPath("$.records[0].sourceUpdatedAt").value(TIMESTAMP));
    }

    private MockMultipartFile file(String csv) {
        return new MockMultipartFile("file", "synthetic.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8));
    }
}
