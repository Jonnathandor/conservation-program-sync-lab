package com.jonnathangarcia.conservationsync;

import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "meadowline.demo.password=synthetic-test-password")
@Import({TestcontainersConfiguration.class, ImportExpiredClaimHttpTest.ParserConfig.class})
class ImportExpiredClaimHttpTest {
    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    ExpiringParser parser;

    @Test
    void expiredDuringParseReturnsClaimLostAndCanRetry() throws Exception {
        UUID attemptId = UUID.randomUUID();
        String sourceId = "EXPIRED-" + UUID.randomUUID();
        String csv = "source_id,region_code,status,area_hectares,source_updated_at\n"
            + sourceId + ",MB,ACTIVE,10,2026-08-05T14:00:00Z\n";
        long receiptsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        HttpClient client = HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .followRedirects(HttpClient.Redirect.NEVER).build();

        var loginPage = client.send(HttpRequest.newBuilder(uri("/login")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(loginPage.statusCode()).isEqualTo(200);
        String loginToken = capture(loginPage.body(), "name=\"_csrf\"[^>]*value=\"([^\"]+)\"");
        String form = "username=demo&password=synthetic-test-password&_csrf="
            + URLEncoder.encode(loginToken, StandardCharsets.UTF_8);
        var login = client.send(HttpRequest.newBuilder(uri("/login"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(302);
        var csrf = client.send(HttpRequest.newBuilder(uri("/api/csrf")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(csrf.statusCode()).isEqualTo(200);
        String header = capture(csrf.body(), "\"headerName\"\\s*:\\s*\"([^\"]+)\"");
        String token = capture(csrf.body(), "\"token\"\\s*:\\s*\"([^\"]+)\"");

        parser.arm(attemptId);
        var failed = upload(client, attemptId, csv, header, token);
        assertThat(parser.expired.get()).isEqualTo(1);
        assertThat(failed.statusCode()).isEqualTo(409);
        assertThat(failed.body()).contains("ATTEMPT_CLAIM_LOST", "same attemptId", "CSV bytes", "retryOf", "newer claim");
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, attemptId))
            .isEqualTo("STALLED");
        assertThat(recordCount(sourceId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(receiptsBefore);

        var retry = upload(client, attemptId, csv, header, token);
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Location")).isPresent();
        assertThat(recordCount(sourceId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(receiptsBefore + 1);
        String version = jdbc.queryForObject("SELECT xmin::text FROM program_record WHERE source_id = ?", String.class, sourceId);
        var replay = upload(client, attemptId, csv, header, token);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Location")).isEqualTo(retry.headers().firstValue("Location"));
        assertThat(replay.body()).isEqualTo(retry.body());
        assertThat(recordCount(sourceId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(receiptsBefore + 1);
        assertThat(jdbc.queryForObject("SELECT xmin::text FROM program_record WHERE source_id = ?", String.class, sourceId))
            .isEqualTo(version);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private long recordCount(String sourceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, sourceId);
    }

    private static String capture(String body, String pattern) {
        var matcher = Pattern.compile(pattern).matcher(body);
        assertThat(matcher.find()).as("Expected token in response").isTrue();
        return matcher.group(1);
    }

    private HttpResponse<String> upload(HttpClient client, UUID id, String csv, String header, String token)
            throws IOException, InterruptedException {
        String boundary = "TestBoundary" + UUID.randomUUID().toString().replace("-", "");
        String body = "--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"file\"; filename=\"import.csv\"\r\n"
            + "Content-Type: text/csv\r\n\r\n" + csv + "\r\n"
            + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"attemptId\"\r\n\r\n"
            + id + "\r\n--" + boundary + "--\r\n";
        var request = HttpRequest.newBuilder(uri("/api/imports"))
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header(header, token)
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ParserConfig {
        @Bean
        @Primary
        ExpiringParser expiringParser(JdbcTemplate jdbc) {
            return new ExpiringParser(jdbc);
        }
    }

    static class ExpiringParser extends ProgramCsvParser {
        final JdbcTemplate jdbc;
        final AtomicReference<UUID> target = new AtomicReference<>();
        final AtomicInteger expired = new AtomicInteger();

        ExpiringParser(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        void arm(UUID id) {
            expired.set(0);
            target.set(id);
        }

        @Override
        public List<ProgramCsvRow> parse(InputStream input) throws IOException {
            UUID id = target.getAndSet(null);
            if (id != null) {
                expired.set(jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ? AND state = 'RUNNING'", id));
            }
            return super.parse(input);
        }
    }
}
