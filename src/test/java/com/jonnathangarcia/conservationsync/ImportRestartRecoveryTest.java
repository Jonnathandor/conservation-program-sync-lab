package com.jonnathangarcia.conservationsync;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ImportRestartRecoveryTest {
    @Test
    void rollsBackBeforeCommitAndRecoversAfterContextRestart() throws Exception {
        UUID attemptId = UUID.randomUUID();
        String validId = "RESTART-VALID-" + UUID.randomUUID();
        String invalidId = "RESTART-INVALID-" + UUID.randomUUID();
        String csv = "source_id,region_code,status,area_hectares,source_updated_at\n"
                + validId + ",MB,ACTIVE,10,2026-08-05T14:00:00Z\n"
                + invalidId + ",MB,ACTIVE,not-a-number,2026-08-05T14:00:00Z\n";
        MockMultipartFile file = new MockMultipartFile("file", "synthetic.csv", "text/csv",
                csv.getBytes(StandardCharsets.UTF_8));

        try (PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))) {
            postgres.start();
            try (ConfigurableApplicationContext before = start(postgres)) {
                JdbcTemplate jdbc = before.getBean(JdbcTemplate.class);
                installFailure(jdbc, attemptId, validId, invalidId);
                var controller = before.getBean(ProgramImportController.class);
                assertThatThrownBy(() -> controller.importPrograms(file, null, attemptId))
                        .hasStackTraceContaining("synthetic pre-commit failure");
                assertThat(jdbc.queryForObject("SELECT count(*) FROM program_record WHERE source_id = ?", Long.class,
                        validId)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM program_record_quarantine WHERE source_id = ?",
                        Long.class, invalidId)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM import_receipt", Long.class)).isZero();
                assertThat(
                        jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, attemptId))
                        .isEqualTo("STALLED");
                assertThat(jdbc.queryForObject("SELECT receipt_id FROM import_attempt WHERE id = ?", UUID.class,
                        attemptId)).isNull();
                jdbc.execute("DROP TRIGGER fail_completion ON import_attempt");
                jdbc.execute("DROP FUNCTION fail_completion()");
            }
            try (ConfigurableApplicationContext after = start(postgres)) {
                JdbcTemplate jdbc = after.getBean(JdbcTemplate.class);
                assertThat(
                        jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, attemptId))
                        .isEqualTo("STALLED");
                var controller = after.getBean(ProgramImportController.class);
                var result = controller.importPrograms(file, null, attemptId);
                assertThat(result.getStatusCode().value()).isEqualTo(201);
                assertThat(result.getHeaders().getLocation()).isNotNull();
                assertThat(
                        jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, attemptId))
                        .isEqualTo("SUCCEEDED");
                assertThat(jdbc.queryForObject("SELECT claim_generation FROM import_attempt WHERE id = ?", Long.class,
                        attemptId)).isEqualTo(2L);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM program_record WHERE source_id = ?", Long.class,
                        validId)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM program_record_quarantine WHERE source_id = ?",
                        Long.class, invalidId)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM import_receipt", Long.class)).isEqualTo(1L);
                var replay = controller.importPrograms(file, null, attemptId);
                assertThat(replay.getHeaders().getLocation()).isEqualTo(result.getHeaders().getLocation());
                assertThat(replay.getBody()).isEqualTo(result.getBody());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM program_record WHERE source_id = ?", Long.class,
                        validId)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM import_receipt", Long.class)).isEqualTo(1L);
            }
        }
    }

    private ConfigurableApplicationContext start(PostgreSQLContainer postgres) {
        return new SpringApplicationBuilder(ConservationProgramSyncLabApplication.class).run(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(), "--server.port=0",
                "--meadowline.demo.password=synthetic-test-password");
    }

    private void installFailure(JdbcTemplate jdbc, UUID id, String validId, String invalidId) {
        jdbc.execute(("CREATE FUNCTION fail_completion() RETURNS trigger LANGUAGE plpgsql AS $$ "
                + "BEGIN IF NEW.state = 'SUCCEEDED' AND NEW.id = '%s'::uuid THEN "
                + "IF (SELECT count(*) FROM program_record WHERE source_id = '%s') <> 1 "
                + "OR (SELECT count(*) FROM program_record_quarantine WHERE source_id = '%s') <> 1 "
                + "OR (SELECT count(*) FROM import_receipt WHERE id = NEW.receipt_id) <> 1 "
                + "THEN RAISE EXCEPTION 'fixture incomplete'; END IF; "
                + "RAISE EXCEPTION 'synthetic pre-commit failure'; END IF; RETURN NEW; END; $$")
                .formatted(id, validId, invalidId));
        jdbc.execute(
                "CREATE TRIGGER fail_completion BEFORE UPDATE ON import_attempt FOR EACH ROW EXECUTE FUNCTION fail_completion()");
    }
}