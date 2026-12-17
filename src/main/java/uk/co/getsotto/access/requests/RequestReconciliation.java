package uk.co.getsotto.access.requests;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.DeadlineCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RequestReconciliation {
    private static final Logger LOG = LoggerFactory.getLogger(RequestReconciliation.class);
    private static final int BATCH_SIZE = 16;
    private static final int OPEN_REQUEST_SLOTS = 12;
    private static final String ELAPSED_APPROVAL_REASON = "The approved temporary access period ended without a matching grant.";
    private final JdbcTemplate db;
    private final OrganisationConnections connections;
    private final Clock clock;
    private final String issuer;
    private final Duration interval;

    RequestReconciliation(JdbcTemplate db, OrganisationConnections connections, Clock clock,
            @Value("${access.sotto.issuer}") String issuer, @Value("${access.reconciliation.interval:1m}") Duration interval) {
        if (interval.compareTo(Duration.ofSeconds(1)) < 0) throw new IllegalArgumentException("Check interval must be at least one second");
        this.db = db;
        this.connections = connections;
        this.clock = clock;
        this.issuer = issuer;
        this.interval = interval;
    }

    private record Claim(UUID id, String org, String env, String requester, Instant due, Timestamp nextCheck, Instant cutoff,
                         boolean approved, Instant approvedEnd, Long trackedGeneration) {
        boolean approvalElapsed() {
            return approved && approvedEnd != null && !approvedEnd.isAfter(cutoff);
        }
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void checkDue() {
        Instant cutoff = clock.instant();
        Duration oldest = Duration.ZERO;
        int unavailable = 0;
        int checked = 0;
        while (checked < BATCH_SIZE) {
            boolean openFirst = checked < OPEN_REQUEST_SLOTS;
            Claim claim = claim(cutoff, !openFirst);
            if (claim == null) claim = claim(cutoff, openFirst);
            if (claim == null) break;
            checked++;
            Duration delay = Duration.between(claim.due(), cutoff);
            if (delay.compareTo(oldest) > 0) oldest = delay;
            try {
                if (claim.approvedEnd() != null || claim.trackedGeneration() != null) {
                    checkTemporary(claim);
                    continue;
                }
                var check = connections.checkGrant(claim.org(), claim.env(), claim.requester());
                if (check.status() == GrantStatus.ABSENT) {
                    if (claim.approved()) recordMissingGrant(claim, check);
                } else {
                    record(claim, check);
                }
            } catch (OrganisationConnections.MetadataUnavailable | AccessDeniedException failure) {
                unavailable++;
            }
        }
        if (checked > 0) LOG.debug("Checked {} requests in {} ms", checked, Duration.between(cutoff, clock.instant()).toMillis());
        if (unavailable > 0 || oldest.compareTo(interval) >= 0) {
            LOG.warn("Request reconciliation: {} unavailable checks, oldest check {} seconds overdue", unavailable, oldest.toSeconds());
        }
    }

    private Claim claim(Instant cutoff, boolean history) {
        // Commit each deadline before contacting Sotto. A restart retries after that deadline.
        String eligible = history
                ? "r.state = 'Fulfilled' AND r.tracked_grant_generation IS NOT NULL AND r.observed_deadline_status <> 'removed'"
                : "r.state IN ('Pending', 'Approved')";
        return db.query("""
                WITH due AS (
                    SELECT r.id, r.next_check_at FROM access_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE r.issuer = ? AND c.active_attempt IS NOT NULL AND %s AND r.next_check_at <= ?
                    ORDER BY r.next_check_at, r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                ), claimed AS (
                    UPDATE access_requests r SET next_check_at = ?, grant_absent_attempt = NULL FROM due WHERE r.id = due.id
                    RETURNING r.id, r.org_id, r.env_id, r.requester_id, due.next_check_at AS due_at, r.next_check_at,
                              r.state, r.tracked_grant_generation
                )
                SELECT c.*, (SELECT h.approved_end_at FROM request_history h
                             WHERE h.request_id = c.id AND h.state = 'Approved' ORDER BY h.id DESC LIMIT 1)
                FROM claimed c
                """.formatted(eligible), rs -> {
                    if (!rs.next()) return null;
                    Timestamp approvedEnd = rs.getTimestamp(9);
                    return new Claim(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getTimestamp(5).toInstant(), rs.getTimestamp(6), cutoff, "Approved".equals(rs.getString(7)),
                            approvedEnd == null ? null : approvedEnd.toInstant(), rs.getObject(8, Long.class));
                }, issuer, Timestamp.from(cutoff), Timestamp.from(cutoff.plus(interval)));
    }

    private void checkTemporary(Claim claim) {
        var deadline = connections.checkGrantDeadline(claim.org(), claim.env(), claim.requester(), claim.trackedGeneration());
        var observation = deadline.observation();
        recordDeadline(claim, deadline);
        if (!claim.approved() || observation.supported() && observation.status() != DeadlineStatus.UNAVAILABLE
                && observation.status() != DeadlineStatus.REMOVED) return;

        var grant = connections.checkGrant(claim.org(), claim.env(), claim.requester());
        if (!deadline.activeAttempt().equals(grant.activeAttempt())) return;
        if (grant.status() == GrantStatus.ABSENT) recordMissingGrant(claim, grant);
        if (grant.status() == GrantStatus.REQUESTER_LEFT) record(claim, grant);
    }

    private void recordDeadline(Claim claim, DeadlineCheck check) {
        var observation = check.observation();
        boolean temporaryGrant = observation.supported() && (observation.status() == DeadlineStatus.SCHEDULED
                || observation.status() == DeadlineStatus.OVERDUE);
        boolean exact = claim.approvedEnd() != null && claim.approvedEnd().equals(observation.deadlineAt());
        boolean matches = claim.approved() && temporaryGrant && exact;
        boolean unrelatedRemoval = observation.status() == DeadlineStatus.REMOVED && claim.trackedGeneration() == null;
        DeadlineStatus status = unrelatedRemoval || !observation.supported() ? DeadlineStatus.UNAVAILABLE : observation.status();
        String observedStatus = temporaryGrant && !exact
                ? (status == DeadlineStatus.OVERDUE ? "overdue_mismatch" : "mismatch")
                : status.name().toLowerCase(Locale.ROOT);
        Timestamp recordedEnd = status == DeadlineStatus.UNAVAILABLE ? null : timestamp(observation.deadlineAt());
        Instant checkedAt = clock.instant();
        boolean close = claim.approvalElapsed()
                && (status == DeadlineStatus.PERMANENT || temporaryGrant && !exact);
        db.update("""
                WITH active AS (
                    SELECT 1 FROM available_organisation_connections
                    WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                ), changed AS (
                    UPDATE access_requests
                    SET observed_deadline_status = ?,
                        recorded_end_at = CAST(? AS timestamptz),
                        tracked_grant_generation = CASE WHEN ? THEN CAST(? AS bigint) ELSE tracked_grant_generation END,
                        state = CASE WHEN ? THEN 'Fulfilled' WHEN ? THEN 'Closed' ELSE state END
                    WHERE id = ? AND next_check_at = ? AND state = ?
                        AND tracked_grant_generation IS NOT DISTINCT FROM CAST(? AS bigint)
                        AND EXISTS (SELECT FROM active)
                    RETURNING id, state
                )
                INSERT INTO request_history (request_id, state, recorded_at, closure_reason)
                SELECT id, state, ?, ? FROM changed WHERE ?
                """, issuer, claim.org(), check.activeAttempt(), observedStatus,
                recordedEnd, matches, observation.generation(),
                matches, close, claim.id(), claim.nextCheck(), claim.approved() ? "Approved" : "Fulfilled",
                claim.trackedGeneration(), Timestamp.from(checkedAt), close ? ELAPSED_APPROVAL_REASON : null, matches || close);
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private void recordMissingGrant(Claim claim, GrantCheck check) {
        Instant checkedAt = clock.instant();
        boolean close = claim.approvalElapsed();
        db.update("""
                WITH active AS (
                    SELECT 1 FROM available_organisation_connections
                    WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                ), changed AS (
                    UPDATE access_requests
                    SET grant_absent_attempt = ?, state = CASE WHEN ? THEN 'Closed' ELSE state END
                    WHERE id = ? AND next_check_at = ? AND state = 'Approved' AND EXISTS (SELECT FROM active)
                    RETURNING id, state
                )
                INSERT INTO request_history (request_id, state, recorded_at, closure_reason)
                SELECT id, state, ?, ? FROM changed WHERE state = 'Closed'
                """, issuer, claim.org(), check.activeAttempt(), close ? null : check.activeAttempt(), close,
                claim.id(), claim.nextCheck(), Timestamp.from(checkedAt), ELAPSED_APPROVAL_REASON);
    }

    private void record(Claim claim, GrantCheck check) {
        // A later claim or a replacement credential invalidates this observation. The update
        // evaluates the winning request state under its row lock and appends exactly one event.
        db.update("""
                WITH active AS (
                    SELECT 1 FROM available_organisation_connections WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                ), changed AS (
                    UPDATE access_requests
                    SET state = CASE WHEN ? THEN 'Closed' WHEN state = 'Approved' THEN 'Fulfilled' ELSE 'Access already granted' END
                    WHERE id = ? AND next_check_at = ? AND state IN ('Pending', 'Approved') AND EXISTS (SELECT FROM active)
                        AND (? OR state = 'Pending' OR requested_end_at IS NULL)
                    RETURNING id, state
                )
                INSERT INTO request_history (request_id, state, recorded_at, closure_reason)
                SELECT id, state, ?, CASE WHEN state = 'Closed' THEN 'Requester is no longer a member.' END FROM changed
                """, issuer, claim.org(), check.activeAttempt(), check.status() == GrantStatus.REQUESTER_LEFT,
                claim.id(), claim.nextCheck(), check.status() == GrantStatus.REQUESTER_LEFT, Timestamp.from(clock.instant()));
    }
}
