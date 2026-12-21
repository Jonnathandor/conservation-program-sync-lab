package com.jonnathangarcia.conservationsync;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProgramImportAttemptService {
    public enum Outcome {
        CLAIMED, IN_PROGRESS, REPLAY, CONFLICT
    }

    public record Reservation(Outcome outcome, UUID claimToken, long claimGeneration, UUID receiptId) {
    }

    public record AttemptStatus(String state, boolean reclaimable, UUID receiptId) {}

    private record Attempt(String fingerprint, UUID retryOf, String state, UUID receiptId, long generation,
            boolean expired) {
    }

    private final JdbcTemplate jdbc;

    public ProgramImportAttemptService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public AttemptStatus findStatus(UUID attemptId) {
        return jdbc.query(
                "SELECT state, (state = 'STALLED' OR (state = 'RUNNING' AND lease_expires_at <= clock_timestamp())) AS reclaimable, receipt_id FROM import_attempt WHERE id = ?",
                rs -> rs.next()
                        ? new AttemptStatus(rs.getString("state"), rs.getBoolean("reclaimable"),
                                rs.getObject("receipt_id", UUID.class))
                        : null,
                attemptId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Reservation reserve(UUID attemptId, String fingerprint, UUID retryOf, Duration lease) {
        Objects.requireNonNull(attemptId, "attemptId");
        if (fingerprint == null || fingerprint.isBlank())
            throw new IllegalArgumentException("fingerprint is required");
        if (lease == null || lease.isZero() || lease.isNegative())
            throw new IllegalArgumentException("positive lease required");
        long leaseMillis = lease.toMillis();
        if (leaseMillis <= 0)
            throw new IllegalArgumentException("lease must be at least 1 ms");
        UUID token = UUID.randomUUID();
        int inserted = jdbc.update(
                "INSERT INTO import_attempt (id, input_fingerprint, retry_of_receipt_id, state, claim_token, claim_generation, lease_expires_at) VALUES (?, ?, ?, 'RUNNING', ?, 1, clock_timestamp() + (? * interval '1 millisecond')) ON CONFLICT (id) DO NOTHING",
                attemptId, fingerprint, retryOf, token, leaseMillis);
        if (inserted == 1)
            return new Reservation(Outcome.CLAIMED, token, 1, null);

        Attempt attempt = jdbc.queryForObject(
                "SELECT input_fingerprint, retry_of_receipt_id, state, receipt_id, claim_generation, lease_expires_at <= clock_timestamp() AS expired FROM import_attempt WHERE id = ? FOR UPDATE",
                (rs, rowNum) -> new Attempt(rs.getString("input_fingerprint"),
                        rs.getObject("retry_of_receipt_id", UUID.class), rs.getString("state"),
                        rs.getObject("receipt_id", UUID.class), rs.getLong("claim_generation"),
                        rs.getBoolean("expired")),
                attemptId);
        if (!fingerprint.equals(attempt.fingerprint()) || !Objects.equals(retryOf, attempt.retryOf()))
            return new Reservation(Outcome.CONFLICT, null, 0, null);
        if ("SUCCEEDED".equals(attempt.state()))
            return new Reservation(Outcome.REPLAY, null, 0, attempt.receiptId());
        if (!attempt.expired())
            return new Reservation(Outcome.IN_PROGRESS, null, 0, null);

        Long generation = jdbc.queryForObject(
                "UPDATE import_attempt SET state = 'RUNNING', claim_token = ?, claim_generation = claim_generation + 1, lease_expires_at = clock_timestamp() + (? * interval '1 millisecond'), updated_at = clock_timestamp() WHERE id = ? RETURNING claim_generation",
                Long.class, token, leaseMillis, attemptId);
        return new Reservation(Outcome.CLAIMED, token, Objects.requireNonNull(generation), null);

    }
    // Holds the live claim row lock until the caller's transaction ends.
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockClaim(UUID attemptId, UUID claimToken, long claimGeneration) {
        var claims = jdbc.queryForList("SELECT 1 FROM import_attempt WHERE id = ? AND state = 'RUNNING' AND claim_token = ? AND claim_generation = ? AND lease_expires_at > clock_timestamp() FOR UPDATE", attemptId, claimToken, claimGeneration);
        if (claims.isEmpty()) {
            throw new ClaimLostException("Import attempt claim is no longer valid");
        }
    }

    // Release only the matching running claim; newer and completed attempts are unchanged.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean releaseClaim(UUID attemptId, UUID claimToken, long claimGeneration) {
        return jdbc.update("UPDATE import_attempt SET state = 'STALLED', lease_expires_at = clock_timestamp(), updated_at = clock_timestamp() WHERE id = ? AND state = 'RUNNING' AND claim_token = ? AND claim_generation = ?", attemptId, claimToken, claimGeneration) == 1;
    }
    public static class ClaimLostException extends IllegalStateException {
        public ClaimLostException(String message) {
            super(message);

        }
    }
}