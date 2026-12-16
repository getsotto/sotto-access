package uk.co.getsotto.access.requests;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineObservation;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RenewalRequests {
    private static final int PAGE_SIZE = 12;
    private static final int BATCH_SIZE = 16;
    private static final Eligibility SELF_HOSTED = new Eligibility(true, true, true, true);
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final OrganisationConnections connections;
    private final String issuer;
    private UUID cursor;
    @Value("${access.renewals.intake-enabled:true}")
    private boolean intakeEnabled = true;

    RenewalRequests(JdbcTemplate db, TransactionTemplate transaction, OrganisationConnections connections,
            @Value("${access.sotto.issuer}") String issuer) {
        this.db = db;
        this.transaction = transaction;
        this.connections = connections;
        this.issuer = issuer;
    }

    record Intake(String label, Long generation, Long revision, Instant currentEnd, UUID openId, boolean canSubmit) {}
    record Entry(UUID id, String label, String requester) {}
    record QueuePage(List<Entry> entries, boolean hasNext) {}
    record Event(String state, String actor, Instant at) {}
    record Detail(String org, String environment, String label, String requester, String state,
                  long generation, long revision, Instant currentEnd, Instant requestedEnd, Instant approvedEnd,
                  UUID predecessorId, URI environmentUrl, boolean mine, boolean canReview, boolean canWithdraw,
                  List<Event> history) {}
    private record Publication(String label, long version, boolean published) {}
    private record Renewal(UUID id, String org, String env, String requester, String state, long generation, long revision,
                           Instant currentEnd, Instant requestedEnd, Instant approvedEnd, UUID predecessor) {}
    static final class Invalid extends RuntimeException {
        Invalid(String message) { super(message); }
    }

    Intake inspect(SottoIdentity actor, String org, String env) {
        Member member = member(actor, org);
        Eligibility policy = policy(actor, member);
        require(policy.readHistory());
        Publication publication = publication(org, env, false);
        if (!publication.published()) throw new AccessRequests.Missing();
        UUID open = open(org, env, actor.userId());
        var grant = observe(member, env, actor.userId());
        boolean renewable = renewable(grant, databaseNow().toInstant());
        return new Intake(publication.label(), grant.generation(), grant.deadlineRevision(), grant.deadlineAt(),
                open, intakeEnabled && policy.submit() && open == null && renewable);
    }

    UUID submit(SottoIdentity actor, String org, String env, Instant requestedEnd) {
        Member member = member(actor, org);
        var policy = policy(actor, member);
        require(policy.readHistory() && policy.submit());
        Publication original = publication(org, env, false);
        if (!original.published()) throw new AccessRequests.Missing();
        var grant = observe(member, env, actor.userId());
        if (!intakeEnabled) throw new Invalid("New renewal requests are paused.");
        var end = timestamp(requestedEnd);
        return transaction.execute(tx -> {
            connections.lockActive(member);
            Publication current = publication(org, env, true);
            if (!current.published() || current.version() != original.version()) throw new AccessRequests.Missing();
            UUID existing = open(org, env, actor.userId());
            if (existing != null) return existing;
            var now = databaseNow();
            if (!renewable(grant, now.toInstant())) throw new Invalid("A current temporary grant is required to request a renewal.");
            requireExtension(end, grant.deadlineAt(), now);
            UUID id = UUID.randomUUID();
            int inserted = db.update("""
                    INSERT INTO access_renewal_requests (id, issuer, org_id, env_id, requester_id, predecessor_request_id,
                        grant_generation, deadline_revision, grant_end_at, requested_end_at, opened_at)
                    VALUES (?, ?, ?, ?, ?, (SELECT id FROM access_requests
                        WHERE issuer = ? AND org_id = ? AND env_id = ? AND requester_id = ? AND tracked_grant_generation = ?
                        ORDER BY id LIMIT 1), ?, ?, ?, ?, ?)
                    ON CONFLICT (issuer, org_id, env_id, requester_id) WHERE state IN ('Pending', 'Approved') DO NOTHING
                    """, id, issuer, org, env, actor.userId(), issuer, org, env, actor.userId(), grant.generation(),
                    grant.generation(), grant.deadlineRevision(), timestamp(grant.deadlineAt()), end, now);
            if (inserted == 0) {
                UUID winner = open(org, env, actor.userId());
                if (winner == null) throw new Invalid("The renewal changed. Try again.");
                return winner;
            }
            append(id, "Pending", actor.userId(), now, null);
            return id;
        });
    }

    QueuePage queue(SottoIdentity actor, String org, int page) {
        Member member = member(actor, org);
        if (!member.scope().role().isAdminOrOwner()) throw new AccessRequests.Missing();
        var policy = policy(actor, member);
        require(policy.readHistory() && policy.review());
        return transaction.execute(tx -> {
            connections.lockActive(member);
            var entries = db.query("""
                    SELECT r.id, p.label, r.requester_id FROM access_renewal_requests r
                    JOIN environment_publications p USING (issuer, org_id, env_id)
                    WHERE r.issuer = ? AND r.org_id = ? AND p.published AND r.state = 'Pending' AND r.requester_id <> ?
                    ORDER BY r.opened_at, r.id LIMIT ? OFFSET ?
                    """, (rs, row) -> new Entry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                    issuer, org, actor.userId(), PAGE_SIZE + 1, (long) (page - 1) * PAGE_SIZE);
            return new QueuePage(List.copyOf(entries.subList(0, Math.min(entries.size(), PAGE_SIZE))), entries.size() > PAGE_SIZE);
        });
    }

    Detail detail(SottoIdentity actor, UUID id) {
        Renewal ref = lookup(id, false);
        Member member = member(actor, ref.org());
        boolean mine = ref.requester().equals(actor.userId());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new AccessRequests.Missing();
        var policy = policy(actor, member);
        require(policy.readHistory());
        return transaction.execute(tx -> {
            connections.lockActive(member);
            Publication publication = publication(ref.org(), ref.env(), true);
            Renewal row = lookup(id, true);
            var history = db.query("""
                    SELECT state, actor_id, recorded_at FROM renewal_history WHERE renewal_id = ? ORDER BY id
                    """, (rs, index) -> new Event(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()), id);
            URI environment = URI.create(issuer).resolve("/app/orgs/" + row.org() + "/environments/" + row.env());
            return new Detail(row.org(), row.env(), publication.label(), row.requester(), row.state(), row.generation(),
                    row.revision(), row.currentEnd(), row.requestedEnd(), row.approvedEnd(), row.predecessor(),
                    environment, mine, !mine && publication.published() && policy.review() && row.state().equals("Pending"),
                    mine && policy.withdrawOwn() && AccessRequests.Action.WITHDRAW.accepts(row.state()), history);
        });
    }

    boolean act(SottoIdentity actor, UUID id, AccessRequests.Action action, Instant approvedEnd) {
        Renewal ref = lookup(id, false);
        Member member = member(actor, ref.org());
        boolean mine = ref.requester().equals(actor.userId());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new AccessRequests.Missing();
        if (mine != (action == AccessRequests.Action.WITHDRAW)) throw new AccessDeniedException("Action unavailable to this person");
        var policy = policy(actor, member);
        require(action == AccessRequests.Action.WITHDRAW ? policy.withdrawOwn() : policy.review());
        if (!action.accepts(ref.state())) return false;
        boolean approving = action == AccessRequests.Action.APPROVE;
        var grant = approving ? observe(member, ref.env(), ref.requester()) : null;
        return transaction.execute(tx -> {
            connections.lockActive(member);
            Publication publication = publication(ref.org(), ref.env(), true);
            Renewal row = lookup(id, true);
            if (!action.accepts(row.state()) || !publication.published() && action != AccessRequests.Action.WITHDRAW) return false;
            var now = databaseNow();
            var end = timestamp(approvedEnd);
            if (approving) {
                if (!baseline(row, grant) || !renewable(grant, now.toInstant()))
                    throw new Invalid("The temporary grant changed or is no longer available for renewal.");
                requireExtension(end, row.currentEnd(), now);
            }
            return transition(row, action.outcome, actor.userId(), now, approving ? end : null);
        });
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void reconcile() {
        var ids = db.query("""
                SELECT r.id FROM access_renewal_requests r
                JOIN available_organisation_connections c USING (issuer, org_id)
                WHERE r.issuer = ? AND c.active_attempt IS NOT NULL AND NOT c.purge_confirmed
                    AND r.state IN ('Pending', 'Approved') AND (?::uuid IS NULL OR r.id > ?::uuid)
                ORDER BY r.id LIMIT ?
                """, (rs, index) -> rs.getObject(1, UUID.class), issuer, cursor, cursor, BATCH_SIZE);
        cursor = ids.size() == BATCH_SIZE ? ids.getLast() : null;
        for (UUID id : ids) {
            try {
                reconcile(id);
            } catch (MetadataUnavailable | AccessDeniedException | AccessRequests.Missing ignored) {
                // A later scan can retry while the renewal remains open.
            }
        }
    }

    private void reconcile(UUID id) {
        Renewal row = lookup(id, false);
        var check = connections.checkGrantDeadline(row.org(), row.env(), row.requester(), null);
        var grant = check.observation();
        boolean sameGeneration = Objects.equals(grant.generation(), row.generation());
        boolean known = grant.supported() && grant.generation() != null && grant.status() != DeadlineStatus.UNAVAILABLE
                && (grant.status() != DeadlineStatus.REMOVED || sameGeneration);
        boolean absent = false;
        if (!known) {
            var presence = connections.checkGrant(row.org(), row.env(), row.requester());
            if (!check.activeAttempt().equals(presence.activeAttempt())) return;
            absent = presence.status() == GrantStatus.ABSENT || presence.status() == GrantStatus.REQUESTER_LEFT;
        }
        boolean revocationConfirmed = absent;
        transaction.executeWithoutResult(tx -> {
            if (!Boolean.TRUE.equals(db.query("""
                    SELECT 1 FROM available_organisation_connections
                    WHERE issuer = ? AND org_id = ? AND active_attempt = ? AND NOT purge_confirmed FOR SHARE
                    """, (ResultSet rs) -> rs.next(), issuer, row.org(), check.activeAttempt()))) return;
            Publication publication = publication(row.org(), row.env(), true);
            if (!publication.published()) {
                transition(row, "Closed", null, databaseNow(), null);
                return;
            }
            if (revocationConfirmed) {
                transition(row, "Superseded", null, databaseNow(), null);
                return;
            }
            if (!known) return;
            String state = null;
            if (row.approvedEnd() != null && row.state().equals("Approved") && sameGeneration && dated(grant)
                    && grant.deadlineRevision() != null && grant.deadlineRevision() > row.revision()
                    && row.approvedEnd().equals(grant.deadlineAt())) {
                state = "Fulfilled";
            } else if (!sameGeneration || grant.status() == DeadlineStatus.REMOVED || grant.status() == DeadlineStatus.PERMANENT
                    || dated(grant) && grant.deadlineRevision() != null && grant.deadlineRevision() > row.revision()) {
                state = "Superseded";
            }
            if (state != null) transition(row, state, null, databaseNow(), null);
        });
    }

    private boolean transition(Renewal row, String state, String actor, OffsetDateTime now, OffsetDateTime approvedEnd) {
        int changed = db.update("UPDATE access_renewal_requests SET state = ? WHERE issuer = ? AND id = ? AND state = ?",
                state, issuer, row.id(), row.state());
        if (changed == 0) return false;
        append(row.id(), state, actor, now, approvedEnd);
        return true;
    }

    private void append(UUID id, String state, String actor, OffsetDateTime now, OffsetDateTime approvedEnd) {
        db.update("""
                INSERT INTO renewal_history (renewal_id, state, actor_id, recorded_at, approved_end_at) VALUES (?, ?, ?, ?, ?)
                """, id, state, actor, now, approvedEnd);
    }

    private Renewal lookup(UUID id, boolean lock) {
        Renewal row = db.query("""
                SELECT r.id, r.org_id, r.env_id, r.requester_id, r.state, r.grant_generation, r.deadline_revision,
                    r.grant_end_at, r.requested_end_at, h.approved_end_at, r.predecessor_request_id
                FROM access_renewal_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                LEFT JOIN renewal_history h ON h.renewal_id = r.id AND h.state = 'Approved'
                WHERE r.issuer = ? AND r.id = ? AND NOT c.purge_confirmed
                """ + (lock ? "FOR UPDATE OF r" : ""), rs -> {
                    if (!rs.next()) return null;
                    Timestamp approved = rs.getTimestamp(10);
                    return new Renewal(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getLong(6), rs.getLong(7), rs.getTimestamp(8).toInstant(),
                            rs.getTimestamp(9).toInstant(), approved == null ? null : approved.toInstant(),
                            rs.getObject(11, UUID.class));
                }, issuer, id);
        if (row == null) throw new AccessRequests.Missing();
        return row;
    }

    private UUID open(String org, String env, String requester) {
        return db.query("""
                SELECT id FROM access_renewal_requests
                WHERE issuer = ? AND org_id = ? AND env_id = ? AND requester_id = ? AND state IN ('Pending', 'Approved')
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, issuer, org, env, requester);
    }

    private Publication publication(String org, String env, boolean lock) {
        Publication publication = db.query("""
                SELECT label, publication_version, published FROM environment_publications
                WHERE issuer = ? AND org_id = ? AND env_id = ?
                """ + (lock ? "FOR SHARE" : ""), rs -> rs.next() ? new Publication(rs.getString(1), rs.getLong(2),
                        rs.getBoolean(3)) : null, issuer, org, env);
        if (publication == null) throw new AccessRequests.Missing();
        return publication;
    }

    private DeadlineObservation observe(Member member, String env, String requester) {
        var check = connections.checkGrantDeadline(member.org(), env, requester, null);
        if (!member.activeAttempt().equals(check.activeAttempt())) throw new MetadataUnavailable();
        return check.observation();
    }

    private Member member(SottoIdentity actor, String org) {
        if (actor == null || !issuer.equals(actor.issuer())) throw new AccessRequests.Missing();
        try {
            return connections.requireMember(org, actor);
        } catch (AccessDeniedException denied) {
            throw new AccessRequests.Missing();
        }
    }

    private Eligibility policy(SottoIdentity actor, Member member) {
        return connections.cloudPolicyEnabled() ? connections.eligibility(member.org(), actor, member.activeAttempt()) : SELF_HOSTED;
    }

    private static void require(boolean allowed) {
        if (!allowed) throw new AccessRequests.EligibilityDenied();
    }

    private static boolean dated(DeadlineObservation grant) {
        return grant.status() == DeadlineStatus.SCHEDULED || grant.status() == DeadlineStatus.OVERDUE;
    }

    private static boolean renewable(DeadlineObservation grant, Instant now) {
        return grant.supported() && grant.status() == DeadlineStatus.SCHEDULED && grant.generation() != null
                && grant.deadlineRevision() != null && grant.deadlineAt() != null && grant.deadlineAt().isAfter(now);
    }

    private static boolean baseline(Renewal row, DeadlineObservation grant) {
        return Objects.equals(grant.generation(), row.generation()) && Objects.equals(grant.deadlineRevision(), row.revision())
                && row.currentEnd().equals(grant.deadlineAt());
    }

    private static void requireExtension(OffsetDateTime end, Instant current, OffsetDateTime now) {
        if (end == null || end.getYear() > 9999 || !end.isAfter(now) || !end.toInstant().isAfter(current))
            throw new Invalid("Choose a future deadline after the grant’s current deadline.");
    }

    private OffsetDateTime databaseNow() {
        return db.queryForObject("SELECT clock_timestamp()", (rs, row) -> rs.getObject(1, OffsetDateTime.class));
    }

    private static OffsetDateTime timestamp(Instant end) {
        if (end == null) return null;
        try {
            return end.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
        } catch (java.time.DateTimeException invalid) {
            throw new Invalid("Choose a valid renewal deadline.");
        }
    }
}
