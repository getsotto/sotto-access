package uk.co.getsotto.access.requests;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RequestNotifications {
    private static final Logger LOG = LoggerFactory.getLogger(RequestNotifications.class);
    private static final int PAGE_SIZE = 12;

    record Notice(UUID request, String state, Instant at) {}
    record GrantDigest(LocalDate day, long count) {}
    record Inbox(boolean enabled, List<Notice> notices, boolean hasNext, GrantDigest grantDigest) {}
    private record Viewer(Member member, boolean reviewer) {}

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final boolean grantReminders;
    private final Duration initialWait;

    RequestNotifications(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction,
            Clock clock, @Value("${access.grant-reminders.enabled:true}") boolean grantReminders,
            @Value("${access.grant-reminders.initial-wait:24h}") Duration initialWait) {
        if (initialWait.isNegative()) throw new IllegalArgumentException("Grant reminder wait cannot be negative");
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
        this.clock = clock;
        this.grantReminders = grantReminders;
        this.initialWait = initialWait;
    }

    Inbox inbox(SottoIdentity actor, String org, int page) {
        var viewer = viewer(actor, org);
        var member = viewer.member();
        return transaction.execute(tx -> {
            connections.lockActive(member);
            // Derive notices from immutable, committed events. There is no delivery record to replay.
            var inbox = db.query("""
                    SELECT notice.request_id, notice.state, notice.recorded_at
                    FROM notification_preferences p
                    LEFT JOIN LATERAL (
                        SELECT h.request_id, h.state, h.recorded_at, h.id
                        FROM access_requests r JOIN request_history h ON h.request_id = r.id
                        LEFT JOIN environment_review_policies policy
                          ON (policy.issuer, policy.org_id, policy.env_id, policy.version)
                           = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                        WHERE r.issuer = p.issuer AND r.org_id = p.org_id AND h.recorded_at >= p.enabled_since
                          AND ((r.requester_id = p.user_id AND h.state IN ('Approved', 'Declined'))
                            OR (? AND r.requester_id <> p.user_id AND h.state = 'Pending' AND r.state = 'Pending'
                              AND (policy.reviewer_group_id IS NULL OR EXISTS (
                                  SELECT 1 FROM reviewer_group_members gm
                                  WHERE (gm.issuer, gm.org_id, gm.group_id, gm.user_id)
                                    = (r.issuer, r.org_id, policy.reviewer_group_id, p.user_id)))))
                        ORDER BY h.recorded_at DESC, h.id DESC LIMIT ? OFFSET ?
                    ) notice ON true
                    WHERE p.issuer = ? AND p.org_id = ? AND p.user_id = ?
                    ORDER BY notice.recorded_at DESC, notice.id DESC
                    """, rs -> {
                if (!rs.next()) return new Inbox(false, List.of(), false, null);
                var notices = new ArrayList<Notice>();
                do {
                    UUID request = rs.getObject(1, UUID.class);
                    if (request != null) notices.add(new Notice(request, rs.getString(2), rs.getTimestamp(3).toInstant()));
                } while (rs.next());
                return new Inbox(true, notices.stream().limit(PAGE_SIZE).toList(), notices.size() > PAGE_SIZE, null);
            }, viewer.reviewer(), PAGE_SIZE + 1, (page - 1L) * PAGE_SIZE,
                    member.issuer(), member.org(), actor.userId());
            if (!grantReminders || !viewer.reviewer() || !inbox.enabled() || page != 1) return inbox;
            // Recover from a failed digest statement while retaining the connection lock and ordinary notices.
            Object savepoint = tx.createSavepoint();
            try {
                return new Inbox(true, inbox.notices(), inbox.hasNext(), grantDigest(actor, member));
            } catch (DataAccessException failure) {
                tx.rollbackToSavepoint(savepoint);
                LOG.warn("Unable to load awaiting grant digest ({})", failure.getClass().getSimpleName());
                return inbox;
            } finally {
                tx.releaseSavepoint(savepoint);
            }
        });
    }

    private GrantDigest grantDigest(SottoIdentity actor, Member member) {
        Instant now = clock.instant();
        // One current digest per UTC day. Recompute the count from fresh checks instead of replaying old notifications.
        long count = db.queryForObject("""
                SELECT count(*) FROM access_requests r
                JOIN notification_preferences p USING (issuer, org_id)
                LEFT JOIN environment_review_policies policy
                  ON (policy.issuer, policy.org_id, policy.env_id, policy.version)
                   = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                JOIN LATERAL (
                    SELECT recorded_at, approved_end_at FROM request_history
                    WHERE request_id = r.id AND state = 'Approved' ORDER BY id DESC LIMIT 1
                ) approval ON true
                WHERE r.issuer = ? AND r.org_id = ? AND p.user_id = ? AND r.requester_id <> p.user_id
                  AND (policy.reviewer_group_id IS NULL OR EXISTS (
                      SELECT 1 FROM reviewer_group_members gm
                      WHERE (gm.issuer, gm.org_id, gm.group_id, gm.user_id)
                        = (r.issuer, r.org_id, policy.reviewer_group_id, p.user_id)))
                  AND r.state = 'Approved' AND r.grant_absent_attempt = ? AND r.next_check_at > ?
                  AND approval.recorded_at <= ?
                  AND (approval.approved_end_at IS NULL OR approval.approved_end_at > ?)
                """, Long.class, member.issuer(), member.org(), actor.userId(), member.activeAttempt(),
                Timestamp.from(now), Timestamp.from(now.minus(initialWait)), Timestamp.from(now));
        return count == 0 ? null : new GrantDigest(LocalDate.ofInstant(now, ZoneOffset.UTC), count);
    }

    void setEnabled(SottoIdentity actor, String org, boolean enabled) {
        if (!enabled) {
            // Consent withdrawal only deletes the signed-in actor's setting. It needs no upstream lookup.
            db.update("DELETE FROM notification_preferences WHERE issuer = ? AND org_id = ? AND user_id = ?",
                    actor.issuer(), org, actor.userId());
            return;
        }
        var member = viewer(actor, org).member();
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(member);
            db.update("""
                    INSERT INTO notification_preferences (issuer, org_id, user_id) VALUES (?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, member.issuer(), member.org(), actor.userId());
        });
    }

    private Viewer viewer(SottoIdentity actor, String org) {
        var member = connections.requireMember(org, actor);
        boolean reviewer = member.scope().role().isAdminOrOwner();
        if (!connections.cloudPolicyEnabled()) return new Viewer(member, reviewer);
        var policy = connections.eligibility(org, actor, member.activeAttempt());
        if (!policy.readHistory()) throw new AccessRequests.EligibilityDenied();
        return new Viewer(member, reviewer && policy.review());
    }
}
