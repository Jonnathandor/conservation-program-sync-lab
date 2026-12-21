package com.jonnathangarcia.conservationsync;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "meadowline.demo.password=synthetic-test-password")
@Import(TestcontainersConfiguration.class)
class ProgramImportAttemptServiceTest {
    private static final Duration LEASE = Duration.ofMinutes(5);

    @Autowired
    ProgramImportAttemptService service;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ProgramImportReceiptService receiptService;

    @Test
    void claimsConflictsAndReclaimsExpiredLease() {
        UUID id = UUID.randomUUID();
        var first = service.reserve(id, "hash-a", null, LEASE);
        assertThat(first.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.CLAIMED);
        assertThat(first.claimToken()).isNotNull();
        assertThat(first.claimGeneration()).isEqualTo(1L);
        assertThat(service.reserve(id, "hash-a", null, LEASE).outcome())
                .isEqualTo(ProgramImportAttemptService.Outcome.IN_PROGRESS);
        assertThat(service.reserve(id, "hash-b", null, LEASE).outcome())
                .isEqualTo(ProgramImportAttemptService.Outcome.CONFLICT);
        jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                id);
        var reclaimed = service.reserve(id, "hash-a", null, LEASE);
        assertThat(reclaimed.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.CLAIMED);
        assertThat(reclaimed.claimToken()).isNotEqualTo(first.claimToken());
        assertThat(reclaimed.claimGeneration()).isEqualTo(2L);

    }

    @Test
    void completedAttemptReplaysReceiptAndRejectsChangedRetryContext() {
        UUID id = UUID.randomUUID();
        UUID receiptId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO import_receipt (id, received, created, updated, unchanged, rejected) VALUES (?, 0, 0, 0, 0, 0)",
                receiptId);
        assertThat(service.reserve(id, "hash-a", null, LEASE).outcome())
                .isEqualTo(ProgramImportAttemptService.Outcome.CLAIMED);
        jdbc.update("UPDATE import_attempt SET state = 'SUCCEEDED', receipt_id = ? WHERE id = ?", receiptId, id);
        var replay = service.reserve(id, "hash-a", null, LEASE);
        assertThat(replay.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.REPLAY);
        assertThat(replay.receiptId()).isEqualTo(receiptId);
        assertThat(service.reserve(id, "hash-a", receiptId, LEASE).outcome())
                .isEqualTo(ProgramImportAttemptService.Outcome.CONFLICT);

    }

    @Test
    void simultaneousSameIdHasOneClaim() throws Exception {
        UUID id = UUID.randomUUID();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> contend(id, ready, start));
            var second = pool.submit(() -> contend(id, ready, start));
            boolean bothReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertThat(bothReady).isTrue();
            var firstResult = first.get(10, TimeUnit.SECONDS);
            var secondResult = second.get(10, TimeUnit.SECONDS);
            assertThat(List.of(firstResult.outcome(), secondResult.outcome())).containsExactlyInAnyOrder(
                    ProgramImportAttemptService.Outcome.CLAIMED, ProgramImportAttemptService.Outcome.IN_PROGRESS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM import_attempt WHERE id = ?", Long.class, id))
                    .isEqualTo(1L);

        } finally {
            pool.shutdownNow();

        }
    }

    private ProgramImportAttemptService.Reservation contend(UUID id, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS))
            throw new IllegalStateException("start timed out");
        return service.reserve(id, "race-hash", null, LEASE);

    }

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void lockClaimRequiresTransactionAndRejectsStaleClaims() {
        UUID id = UUID.randomUUID();
        var first = service.reserve(id, "lock-hash", null, LEASE);
        var tx = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> service.lockClaim(id, first.claimToken(), first.claimGeneration()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        tx.executeWithoutResult(status -> service.lockClaim(id, first.claimToken(), first.claimGeneration()));
        jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                id);
        assertThatThrownBy(() -> tx
                .executeWithoutResult(status -> service.lockClaim(id, first.claimToken(), first.claimGeneration())))
                .isInstanceOf(IllegalStateException.class);
        var second = service.reserve(id, "lock-hash", null, LEASE);
        assertThat(second.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.CLAIMED);
        assertThatThrownBy(() -> tx
                .executeWithoutResult(status -> service.lockClaim(id, first.claimToken(), first.claimGeneration())))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tx
                .executeWithoutResult(status -> service.lockClaim(id, second.claimToken(), first.claimGeneration())))
                .isInstanceOf(IllegalStateException.class);
        tx.executeWithoutResult(status -> service.lockClaim(id, second.claimToken(), second.claimGeneration()));
    }

    @Test
    void lockIsHeldUntilTransactionEnds() throws Exception {
        UUID id = UUID.randomUUID();
        var claim = service.reserve(id, "held-lock", null, LEASE);
        var locked = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                service.lockClaim(id, claim.claimToken(), claim.claimGeneration());
                locked.countDown();
                try {
                    if (!finish.await(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("lock test timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '250ms'");
                jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() WHERE id = ?", id);
            })).isInstanceOf(org.springframework.dao.DataAccessException.class).satisfies(
                    ex -> assertThat(((java.sql.SQLException) ex.getCause()).getSQLState()).isEqualTo("55P03"));
            finish.countDown();
            holder.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() WHERE id = ?", id))
                    .isEqualTo(1);
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void claimedImportCommitsAndReplays() {
        UUID id = UUID.randomUUID();
        String sourceId = "CLAIMED-" + UUID.randomUUID();
        var claim = service.reserve(id, "hash-commit", null, LEASE);
        var receipt = receiptService.importAndRecordClaimed(
                List.of(new ProgramCsvRow(sourceId, "MB", "ACTIVE", "10", "2026-08-05T14:00:00Z")), null, id,
                "hash-commit", claim.claimToken(), claim.claimGeneration());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, sourceId))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT receipt_id FROM import_attempt WHERE id = ? AND state = 'SUCCEEDED'",
                UUID.class, id)).isEqualTo(receipt.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt WHERE id = ?", Long.class, receipt.id()))
                .isEqualTo(1L);
        var replay = service.reserve(id, "hash-commit", null, LEASE);
        assertThat(replay.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.REPLAY);
        assertThat(replay.receiptId()).isEqualTo(receipt.id());
        assertThat(service.releaseClaim(id, claim.claimToken(), claim.claimGeneration())).isFalse();
        assertThat(service.reserve(id, "hash-commit", null, LEASE).receiptId()).isEqualTo(receipt.id());
    }

    @Test
    void staleClaimCannotWriteImportedData() {
        UUID id = UUID.randomUUID();
        String sourceId = "STALE-" + UUID.randomUUID();
        var oldClaim = service.reserve(id, "hash-stale", null, LEASE);
        jdbc.update("UPDATE import_attempt SET lease_expires_at = clock_timestamp() - interval '1 second' WHERE id = ?",
                id);
        var currentClaim = service.reserve(id, "hash-stale", null, LEASE);
        Long receiptsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class);
        var rows = List.of(new ProgramCsvRow(sourceId, "MB", "ACTIVE", "10", "2026-08-05T14:00:00Z"));
        assertThatThrownBy(() -> receiptService.importAndRecordClaimed(rows, null, id, "different",
                currentClaim.claimToken(), currentClaim.claimGeneration())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("context");
        assertThatThrownBy(() -> receiptService.importAndRecordClaimed(rows, UUID.randomUUID(), id, "hash-stale",
                currentClaim.claimToken(), currentClaim.claimGeneration())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("context");
        assertThatThrownBy(() -> receiptService.importAndRecordClaimed(rows, null, id, "hash-stale",
                oldClaim.claimToken(), oldClaim.claimGeneration())).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, sourceId))
                .isEqualTo(0L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt", Long.class)).isEqualTo(receiptsBefore);
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        var receipt = receiptService.importAndRecordClaimed(rows, null, id, "hash-stale", currentClaim.claimToken(),
                currentClaim.claimGeneration());
        assertThat(service.reserve(id, "hash-stale", null, LEASE).receiptId()).isEqualTo(receipt.id());
    }

    @Test
    void claimedImportRollsBackDomainReceiptAndCompletionTogether() {
        UUID id = UUID.randomUUID();
        String validId = "ROLLBACK-VALID-" + UUID.randomUUID();
        String invalidId = "ROLLBACK-INVALID-" + UUID.randomUUID();
        var claim = service.reserve(id, "hash-rollback", null, LEASE);
        UUID[] receiptId = new UUID[1];
        var rows = List.of(new ProgramCsvRow(validId, "MB", "ACTIVE", "10", "2026-08-05T14:00:00Z"),
                new ProgramCsvRow(invalidId, "MB", "ACTIVE", "not-a-number", "2026-08-05T14:00:00Z"));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var receipt = receiptService.importAndRecordClaimed(rows, null, id, "hash-rollback", claim.claimToken(),
                    claim.claimGeneration());
            receiptId[0] = receipt.id();
            assertThat(
                    jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, validId))
                    .isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record_quarantine WHERE source_id = ?",
                    Long.class, invalidId)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                    .isEqualTo("SUCCEEDED");
            tx.setRollbackOnly();
        });
        assertThat(receiptId[0]).isNotNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record WHERE source_id = ?", Long.class, validId))
                .isEqualTo(0L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM program_record_quarantine WHERE source_id = ?", Long.class,
                invalidId)).isEqualTo(0L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_receipt WHERE id = ?", Long.class, receiptId[0]))
                .isEqualTo(0L);
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id))
                .isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT receipt_id FROM import_attempt WHERE id = ?", UUID.class, id)).isNull();
        assertThat(service.reserve(id, "hash-rollback", null, LEASE).outcome())
                .isEqualTo(ProgramImportAttemptService.Outcome.IN_PROGRESS);
    }

    @Test
    void releasedClaimCanBeReclaimedAndOldOwnerCannotReleaseNewClaim() {
        UUID id = UUID.randomUUID();
        var first = service.reserve(id, "hash-release", null, LEASE);
        assertThat(service.releaseClaim(id, UUID.randomUUID(), first.claimGeneration())).isFalse();
        assertThat(service.releaseClaim(id, first.claimToken(), first.claimGeneration() + 1)).isFalse();
        assertThat(service.reserve(id, "hash-release", null, LEASE).outcome()).isEqualTo(ProgramImportAttemptService.Outcome.IN_PROGRESS);
        assertThat(service.releaseClaim(id, first.claimToken(), first.claimGeneration())).isTrue();
        assertThat(jdbc.queryForObject("SELECT state FROM import_attempt WHERE id = ?", String.class, id)).isEqualTo("STALLED");
        assertThat(service.releaseClaim(id, first.claimToken(), first.claimGeneration())).isFalse();
        var next = service.reserve(id, "hash-release", null, LEASE);
        assertThat(next.outcome()).isEqualTo(ProgramImportAttemptService.Outcome.CLAIMED);
        assertThat(next.claimToken()).isNotEqualTo(first.claimToken());
        assertThat(next.claimGeneration()).isEqualTo(first.claimGeneration() + 1);
        assertThat(service.releaseClaim(id, first.claimToken(), first.claimGeneration())).isFalse();
        assertThat(service.reserve(id, "hash-release", null, LEASE).outcome()).isEqualTo(ProgramImportAttemptService.Outcome.IN_PROGRESS);
    }
}
