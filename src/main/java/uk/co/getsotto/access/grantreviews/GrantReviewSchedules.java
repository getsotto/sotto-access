package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
import uk.co.getsotto.access.sotto.ConnectionApi.Role;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
public class GrantReviewSchedules {
    private static final int PAGE_SIZE = 20;

    public record Schedule(int intervalDays, OffsetDateTime nextDueAt) {}
    public record Campaign(UUID id, OffsetDateTime scheduledFor, String state) {}
    public record Page(UUID attempt, Schedule schedule, List<Campaign> campaigns, int number, boolean hasOlder) {
        public List<Campaign> waitingCampaigns() {
            return campaigns.stream().filter(campaign -> "WaitingOwnerAuthorisation".equals(campaign.state())).toList();
        }
    }
    private record Due(String issuer, String org, UUID attempt, int intervalDays, OffsetDateTime scheduledFor) {}

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final String issuer;

    GrantReviewSchedules(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction,
            Clock clock, @Value("${access.sotto.issuer}") String issuer) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
        this.clock = clock;
        this.issuer = issuer;
    }

    public Page page(SottoIdentity actor, String org) {
        return page(actor, org, 1);
    }

    public Page page(SottoIdentity actor, String org, int number) {
        if (number < 1) throw new IllegalArgumentException("Invalid schedule page.");
        long offset = (number - 1L) * PAGE_SIZE;
        Member owner = requireOwner(actor, org);
        return transaction.execute(tx -> {
            connections.lockActive(owner);
            var schedules = db.query("""
                    SELECT interval_days, next_due_at FROM grant_review_schedules
                    WHERE (issuer, org_id, active_attempt) = (?, ?, ?)
                    """, (rs, row) -> new Schedule(rs.getInt(1), rs.getObject(2, OffsetDateTime.class)),
                    owner.issuer(), org, owner.activeAttempt());
            var campaigns = db.query("""
                    SELECT id, scheduled_for, state FROM grant_review_campaigns
                    WHERE (issuer, org_id, active_attempt) = (?, ?, ?)
                    ORDER BY scheduled_for DESC LIMIT ? OFFSET ?
                    """, (rs, row) -> new Campaign(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class), rs.getString(3)),
                    owner.issuer(), org, owner.activeAttempt(), PAGE_SIZE + 1, offset);
            boolean hasOlder = campaigns.size() > PAGE_SIZE;
            return new Page(owner.activeAttempt(), schedules.isEmpty() ? null : schedules.getFirst(),
                    List.copyOf(campaigns.subList(0, Math.min(PAGE_SIZE, campaigns.size()))), number, hasOlder);
        });
    }

    public void configure(SottoIdentity actor, String org, UUID attempt, int intervalDays, boolean enabled) {
        Member owner = requireOwner(actor, org);
        if (!owner.activeAttempt().equals(attempt)) throw new OrganisationConnections.MetadataUnavailable();
        if (intervalDays < 1 || intervalDays > 365) {
            throw new IllegalArgumentException("Enter a review interval of 1 to 365 days.");
        }
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(owner);
            var now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            db.update("""
                    INSERT INTO grant_review_schedules AS s
                        (issuer, org_id, active_attempt, interval_days, next_due_at, configured_by, configured_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (issuer, org_id) DO UPDATE SET
                        active_attempt = EXCLUDED.active_attempt,
                        interval_days = EXCLUDED.interval_days,
                        next_due_at = CASE WHEN s.active_attempt = EXCLUDED.active_attempt
                            AND s.interval_days = EXCLUDED.interval_days
                            AND s.next_due_at IS NOT NULL AND EXCLUDED.next_due_at IS NOT NULL
                            THEN s.next_due_at ELSE EXCLUDED.next_due_at END,
                        configured_by = EXCLUDED.configured_by,
                        configured_at = EXCLUDED.configured_at
                    """, owner.issuer(), org, attempt, intervalDays, enabled ? now.plusDays(intervalDays) : null,
                    actor.userId(), now);
        });
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void createDueCampaigns() {
        var now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        transaction.executeWithoutResult(tx -> {
            var slots = db.query("""
                    SELECT s.issuer, s.org_id, s.active_attempt, s.interval_days, s.next_due_at
                    FROM grant_review_schedules s
                    JOIN available_organisation_connections c USING (issuer, org_id, active_attempt)
                    WHERE s.issuer = ? AND s.next_due_at <= ? AND NOT c.purge_confirmed
                    ORDER BY s.next_due_at, s.issuer, s.org_id LIMIT 100
                    FOR SHARE OF c SKIP LOCKED FOR UPDATE OF s SKIP LOCKED
                    """, (rs, row) -> new Due(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class),
                    rs.getInt(4), rs.getObject(5, OffsetDateTime.class)), issuer, now);
            for (Due slot : slots) {
                db.update("""
                        INSERT INTO grant_review_campaigns
                            (id, issuer, org_id, active_attempt, scheduled_for, created_at, state)
                        VALUES (?, ?, ?, ?, ?, ?, 'WaitingOwnerAuthorisation')
                        ON CONFLICT (issuer, org_id, active_attempt, scheduled_for) DO NOTHING
                        """, UUID.randomUUID(), slot.issuer(), slot.org(), slot.attempt(), slot.scheduledFor(), now);
                // After downtime, create one campaign and resume the original cadence.
                long intervals = Duration.between(slot.scheduledFor(), now).toDays() / slot.intervalDays() + 1;
                db.update("""
                        UPDATE grant_review_schedules SET next_due_at = ? WHERE (issuer, org_id) = (?, ?)
                        """, slot.scheduledFor().plusDays(intervals * slot.intervalDays()), slot.issuer(), slot.org());
            }
        });
    }

    private Member requireOwner(SottoIdentity actor, String org) {
        Member member = connections.requireMember(org, actor);
        if (member.scope().role() != Role.OWNER) throw new AccessDeniedException("Only organisation owners can manage grant reviews.");
        return member;
    }
}
