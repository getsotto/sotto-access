package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.grantreviews.GrantInventoryCollector.EnvironmentInventory;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.ConnectionApi.Role;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
public class GrantReviewCampaigns {
    public enum Decision { KEEP, INVESTIGATE, REMOVE }

    public static final class StaleGrant extends IllegalStateException {
        public StaleGrant() {
            super("The grant changed since evidence was collected. Ask an owner to restart the campaign with fresh evidence.");
        }
    }

    /** Construct only from the successful result of the trusted inventory collector. */
    public record VerifiedEvidence(String issuer, String org, UUID activeAttempt, UUID campaignId,
                                   String authorisedBy, Set<String> authorisedEnvironments, Instant fetchStartedAt,
                                   Instant fetchFinishedAt, List<EnvironmentInventory> inventories) {
        public VerifiedEvidence {
            authorisedEnvironments = Set.copyOf(authorisedEnvironments);
            inventories = inventories.stream().map(inventory -> new EnvironmentInventory(inventory.environment(),
                    inventory.snapshot(), inventory.sourceTime(), List.copyOf(inventory.grants()))).toList();
        }
    }

    private record ReviewGrant(String subject, String environment, String assignee, String decision,
                               long generation, long revision) {}

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Clock clock;

    GrantReviewCampaigns(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction, Clock clock) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
        this.clock = clock;
    }

    public void importEvidence(SottoIdentity actor, String org, UUID campaignId, VerifiedEvidence evidence) {
        Member owner = requireReviewer(actor, org, true);
        if (!owner.issuer().equals(evidence.issuer()) || !org.equals(evidence.org())
                || !owner.activeAttempt().equals(evidence.activeAttempt()) || !campaignId.equals(evidence.campaignId())
                || !actor.userId().equals(evidence.authorisedBy())) {
            throw new AccessDeniedException("Grant evidence belongs to a different authorisation.");
        }
        var importedAt = now();
        validate(evidence, importedAt);
        transaction.executeWithoutResult(tx -> {
            lockCampaign(owner, campaignId, "WaitingOwnerAuthorisation");
            var restartedAt = db.queryForObject("SELECT restarted_at FROM grant_review_campaigns WHERE id = ?",
                    (rs, row) -> rs.getObject(1, OffsetDateTime.class), campaignId);
            if (restartedAt != null && evidence.fetchStartedAt().isBefore(restartedAt.toInstant())) {
                throw new IllegalStateException("Inventory collection started before the campaign restarted.");
            }
            db.update("""
                    INSERT INTO grant_review_evidence
                        (campaign_id, fetch_started_at, fetch_finished_at, imported_at, imported_by,
                         environment_count, grant_count)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, campaignId, utc(evidence.fetchStartedAt()), utc(evidence.fetchFinishedAt()), importedAt,
                    actor.userId(), evidence.authorisedEnvironments().size(),
                    evidence.inventories().stream().mapToInt(inventory -> inventory.grants().size()).sum());
            for (var inventory : evidence.inventories()) {
                db.update("""
                        INSERT INTO grant_review_inventory_scopes (campaign_id, environment_id, snapshot, collection_started_at)
                        VALUES (?, ?, ?, ?)
                        """, campaignId, inventory.environment(), inventory.snapshot(), utc(inventory.sourceTime()));
                db.batchUpdate("""
                        INSERT INTO grant_review_grants
                            (campaign_id, grant_id, subject_id, environment_id, generation, revision)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """, inventory.grants().stream().map(grant -> new Object[] { campaignId,
                            UUID.randomUUID().toString(), grant.recipient(), inventory.environment(),
                            grant.generation(), grant.revision()
                        }).toList());
            }
            setState(campaignId, "InReview");
        });
    }

    public record GrantItem(String grantId, String subjectId, String environmentId, long generation, long revision,
                            String assignedTo, Decision decision) {}

    public record Scope(String environmentId, UUID snapshot, OffsetDateTime collectionStartedAt) {}

    public record EvidenceMetadata(String authorisedBy, OffsetDateTime fetchStartedAt, OffsetDateTime fetchFinishedAt,
                                   OffsetDateTime importedAt, OffsetDateTime completedAt) {}

    public record CampaignPage(String state, EvidenceMetadata evidence, List<Scope> scopes,
                               List<GrantItem> grants, boolean hasMore) {}

    public Member authorise(SottoIdentity actor, String org, UUID campaignId) {
        Member owner = requireReviewer(actor, org, true);
        transaction.executeWithoutResult(tx -> lockCampaign(owner, campaignId, "WaitingOwnerAuthorisation"));
        return owner;
    }

    public CampaignPage page(SottoIdentity actor, String org, UUID campaignId, int offset) {
        if (offset < 0) throw new IllegalArgumentException("Invalid grant page offset.");
        Member reviewer = requireReviewer(actor, org, false);
        boolean owner = reviewer.scope().role() == Role.OWNER;
        return transaction.execute(tx -> {
            String state = lockCampaign(reviewer, campaignId, null);
            if (!owner && !Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM grant_review_grants WHERE campaign_id = ? AND assigned_to = ?)
                    """, Boolean.class, campaignId, actor.userId()))) {
                throw new AccessDeniedException("Grant review campaign is unavailable.");
            }
            var metadata = db.query("""
                    SELECT imported_by, fetch_started_at, fetch_finished_at, imported_at, completed_at
                    FROM grant_review_evidence WHERE campaign_id = ?
                    """, (rs, row) -> new EvidenceMetadata(rs.getString(1), rs.getObject(2, OffsetDateTime.class),
                    rs.getObject(3, OffsetDateTime.class), rs.getObject(4, OffsetDateTime.class),
                    rs.getObject(5, OffsetDateTime.class)), campaignId).stream().findFirst().orElse(null);
            var scopes = db.query("""
                    SELECT s.environment_id, s.snapshot, s.collection_started_at
                    FROM grant_review_inventory_scopes s WHERE s.campaign_id = ? AND (? OR EXISTS (
                        SELECT 1 FROM grant_review_grants g WHERE (g.campaign_id, g.environment_id) =
                            (s.campaign_id, s.environment_id) AND g.assigned_to = ?
                    )) ORDER BY s.environment_id
                    """, (rs, row) -> new Scope(rs.getString(1), rs.getObject(2, UUID.class),
                    rs.getObject(3, OffsetDateTime.class)), campaignId, owner, actor.userId());
            var grants = db.query("""
                    SELECT g.grant_id, g.subject_id, g.environment_id, g.generation, g.revision, g.assigned_to,
                        (SELECT d.decision FROM grant_review_decisions d
                         WHERE (d.campaign_id, d.grant_id) = (g.campaign_id, g.grant_id)
                         ORDER BY d.id DESC LIMIT 1) AS decision
                    FROM grant_review_grants g
                    WHERE g.campaign_id = ? AND (? OR g.assigned_to = ?)
                    ORDER BY g.environment_id, g.subject_id LIMIT 51 OFFSET ?
                    """, (rs, row) -> {
                        String decision = rs.getString(7);
                        return new GrantItem(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                                rs.getLong(5), rs.getString(6), decision == null ? null : Decision.valueOf(decision));
                    }, campaignId, owner, actor.userId(), offset);
            boolean hasMore = grants.size() > 50;
            return new CampaignPage(state, metadata, scopes, List.copyOf(grants.subList(0, Math.min(50, grants.size()))),
                    hasMore);
        });
    }

    public void assign(SottoIdentity actor, String org, UUID campaignId, String grantId, String reviewerUserId) {
        Member owner = requireReviewer(actor, org, true);
        Member reviewer = requireReviewer(new SottoIdentity(owner.issuer(), reviewerUserId), org, false);
        if (!owner.activeAttempt().equals(reviewer.activeAttempt())) throw new OrganisationConnections.MetadataUnavailable();
        transaction.executeWithoutResult(tx -> {
            lockCampaign(owner, campaignId, "InReview");
            ReviewGrant grant = reviewGrant(campaignId, grantId);
            requireOpen(grant);
            if (grant.subject().equals(reviewerUserId)) throw new AccessDeniedException("Self-review is prohibited.");
            db.update("""
                    UPDATE grant_review_grants SET assigned_to = ? WHERE campaign_id = ? AND grant_id = ?
                    """, reviewerUserId, campaignId, grantId);
        });
    }

    public void decide(SottoIdentity actor, String org, UUID campaignId, String grantId, Decision decision, String reason) {
        Member reviewer = requireReviewer(actor, org, false);
        if (decision == null || reason == null || reason.isBlank() || reason.length() > 2000) {
            throw new IllegalArgumentException("Enter a decision and a reason of up to 2,000 characters.");
        }
        ReviewGrant recorded = transaction.execute(tx -> decisionTarget(reviewer, actor, campaignId, grantId));
        var observation = connections.grantInventoryObservation(org, reviewer.activeAttempt(), recorded.environment(),
                recorded.subject());
        if (observation == null || (observation.present()
                && (observation.generation() == null || observation.revision() == null))) {
            throw new MetadataUnavailable();
        }
        if (!observation.present() || !Long.valueOf(recorded.generation()).equals(observation.generation())
                || !Long.valueOf(recorded.revision()).equals(observation.revision())) {
            throw new StaleGrant();
        }

        transaction.executeWithoutResult(tx -> {
            ReviewGrant grant = decisionTarget(reviewer, actor, campaignId, grantId);
            if (!recorded.equals(grant)) {
                throw new IllegalStateException("The grant review changed. Reload the campaign and try again.");
            }
            var decidedAt = now();
            db.update("""
                    INSERT INTO grant_review_decisions (campaign_id, grant_id, reviewer_id, decision, reason, decided_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, campaignId, grantId, actor.userId(), decision.name(), reason, decidedAt);
            if (decision == Decision.REMOVE) {
                db.update("""
                        INSERT INTO grant_review_pending_removals
                            (campaign_id, grant_id, subject_id, environment_id, generation, revision, recommended_by, recommended_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, campaignId, grantId, grant.subject(), grant.environment(), grant.generation(), grant.revision(), actor.userId(), decidedAt);
            }
        });
    }

    private ReviewGrant decisionTarget(Member reviewer, SottoIdentity actor, UUID campaignId, String grantId) {
        lockCampaign(reviewer, campaignId, "InReview");
        ReviewGrant grant = reviewGrant(campaignId, grantId);
        if (!actor.userId().equals(grant.assignee()) || actor.userId().equals(grant.subject())) {
            throw new AccessDeniedException("An independent assigned reviewer must decide this grant.");
        }
        requireOpen(grant);
        return grant;
    }

    public record RemovalItem(String grantId, String subject, String environment, long generation) {}
    private record PendingRemoval(UUID campaignId, String grantId, String issuer, String org, UUID attempt,
                                  String subject, String environment, long generation, long revision) {}

    private List<PendingRemoval> findPendingRemovals(String filter, Object... parameters) {
        return db.query("""
                SELECT p.campaign_id, p.grant_id, c.issuer, c.org_id, c.active_attempt,
                       p.subject_id, p.environment_id, p.generation, p.revision
                FROM grant_review_pending_removals p
                JOIN grant_review_campaigns c ON c.id = p.campaign_id
                JOIN available_organisation_connections a
                    USING (issuer, org_id, active_attempt)
                """ + filter, (rs, row) -> new PendingRemoval(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getObject(5, UUID.class), rs.getString(6), rs.getString(7),
                rs.getLong(8), rs.getLong(9)), parameters);
    }

    public List<RemovalItem> pendingRemovals(SottoIdentity actor, String org, UUID campaignId) {
        Member owner = requireReviewer(actor, org, true);
        return transaction.execute(tx -> {
            lockCampaign(owner, campaignId, null);
            return db.query("""
                    SELECT grant_id, subject_id, environment_id, generation FROM grant_review_pending_removals
                    WHERE campaign_id = ? ORDER BY recommended_at, grant_id LIMIT 50
                    """, (rs, row) -> new RemovalItem(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)),
                    campaignId);
        });
    }

    public boolean confirmRemoval(SottoIdentity actor, String org, UUID campaignId, String grantId) {
        Member owner = requireReviewer(actor, org, true);
        PendingRemoval pending = transaction.execute(tx -> {
            lockCampaign(owner, campaignId, null);
            return findPendingRemovals("WHERE p.campaign_id = ? AND p.grant_id = ?", campaignId, grantId)
                    .stream().findFirst().orElse(null);
        });
        return pending != null && confirmPendingRemoval(pending);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void reconcilePendingRemovals() {
        var dueAt = now();
        var due = findPendingRemovals("""
                WHERE p.retry_at <= ? ORDER BY p.retry_at, p.recommended_at, p.campaign_id, p.grant_id LIMIT 16
                """, dueAt);
        for (var pending : due) {
            int claimed = db.update("""
                    UPDATE grant_review_pending_removals SET retry_at = ?
                    WHERE campaign_id = ? AND grant_id = ? AND retry_at <= ?
                    """, dueAt.plusMinutes(1), pending.campaignId(), pending.grantId(), dueAt);
            if (claimed == 1) confirmPendingRemoval(pending);
        }
    }

    private boolean confirmPendingRemoval(PendingRemoval pending) {
        try {
            var observation = connections.grantInventoryObservation(pending.org(), pending.attempt(),
                    pending.environment(), pending.subject());
            if (observation == null || observation.present()
                    || observation.generation() != null || observation.revision() != null) {
                return false;
            }

            return Boolean.TRUE.equals(transaction.execute(tx -> {
                connections.lockActive(new Member(pending.issuer(), pending.org(), pending.attempt(), null));
                return db.update("""
                        DELETE FROM grant_review_pending_removals
                        WHERE campaign_id = ? AND grant_id = ? AND generation = ? AND revision = ?
                        """, pending.campaignId(), pending.grantId(), pending.generation(), pending.revision()) == 1;
            }));
        } catch (MetadataUnavailable | AccessDeniedException unavailable) {
            return false;
        }
    }

    public void restart(SottoIdentity actor, String org, UUID campaignId) {
        Member owner = requireReviewer(actor, org, true);
        transaction.executeWithoutResult(tx -> {
            lockCampaign(owner, campaignId, "InReview");
            db.update("DELETE FROM grant_review_evidence WHERE campaign_id = ?", campaignId);
            db.update("UPDATE grant_review_campaigns SET state = 'WaitingOwnerAuthorisation', restarted_at = ? WHERE id = ?",
                    now(), campaignId);
        });
    }

    public void complete(SottoIdentity actor, String org, UUID campaignId) {
        Member owner = requireReviewer(actor, org, true);
        transaction.executeWithoutResult(tx -> {
            lockCampaign(owner, campaignId, "InReview");
            int completed = db.update("""
                    UPDATE grant_review_evidence e SET completed_at = ?, completed_by = ?
                    WHERE e.campaign_id = ? AND e.environment_count = (
                        SELECT count(*) FROM grant_review_inventory_scopes s WHERE s.campaign_id = e.campaign_id
                    ) AND e.grant_count = (
                        SELECT count(*) FROM grant_review_grants g WHERE g.campaign_id = e.campaign_id
                    ) AND NOT EXISTS (
                        SELECT 1 FROM grant_review_grants g WHERE g.campaign_id = e.campaign_id
                          AND COALESCE((SELECT d.decision FROM grant_review_decisions d
                               WHERE (d.campaign_id, d.grant_id) = (g.campaign_id, g.grant_id)
                               ORDER BY d.id DESC LIMIT 1), '') NOT IN ('KEEP', 'REMOVE')
                    )
                    """, now(), actor.userId(), campaignId);
            if (completed != 1) throw new IllegalStateException("Every grant needs a final review decision.");
            setState(campaignId, "Completed");
        });
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000)
    public void expireCompletedEvidence() {
        transaction.executeWithoutResult(tx -> db.update("""
                WITH expired AS (
                    UPDATE grant_review_campaigns c SET state = 'EvidenceExpired'
                    FROM grant_review_evidence e
                    WHERE e.campaign_id = c.id AND c.state = 'Completed' AND e.completed_at <= ?
                    RETURNING c.id
                )
                DELETE FROM grant_review_evidence e USING expired WHERE e.campaign_id = expired.id
                """, now().minusDays(90)));
    }

    private static void validate(VerifiedEvidence evidence, OffsetDateTime importedAt) {
        if (evidence.authorisedEnvironments().isEmpty() || evidence.fetchStartedAt() == null
                || evidence.fetchFinishedAt() == null || evidence.fetchStartedAt().isAfter(evidence.fetchFinishedAt())
                || evidence.fetchFinishedAt().isAfter(importedAt.toInstant())) {
            throw new IllegalArgumentException("Grant evidence must have a complete scope and valid collection timings.");
        }
        var environments = new HashSet<String>();
        for (var inventory : evidence.inventories()) {
            if (!ConnectionApi.identifier(inventory.environment()) || !environments.add(inventory.environment())
                    || inventory.snapshot() == null || inventory.sourceTime() == null
                    || inventory.sourceTime().isBefore(evidence.fetchStartedAt())
                    || inventory.sourceTime().isAfter(evidence.fetchFinishedAt())) {
                throw new IllegalArgumentException("Grant evidence contains an invalid or duplicate environment snapshot.");
            }
            var recipients = new HashSet<String>();
            for (var grant : inventory.grants()) {
                if (!ConnectionApi.identifier(grant.recipient()) || !recipients.add(grant.recipient())
                        || grant.generation() < 1 || grant.revision() < 1) {
                    throw new IllegalArgumentException("Grant evidence contains an invalid or duplicate grant.");
                }
            }
        }
        if (!environments.equals(evidence.authorisedEnvironments())) {
            throw new IllegalArgumentException("Grant evidence does not cover every authorised environment.");
        }
    }

    private Member requireReviewer(SottoIdentity actor, String org, boolean ownerOnly) {
        Member member = connections.requireMember(org, actor);
        Role role = member.scope().role();
        if (!role.isAdminOrOwner() || (ownerOnly && role != Role.OWNER)
                || !connections.eligibility(org, actor, member.activeAttempt()).review()) {
            throw new AccessDeniedException("The current organisation role does not permit this grant review action.");
        }
        return member;
    }

    private String lockCampaign(Member member, UUID campaignId, String expectedState) {
        connections.lockActive(member);
        var states = db.queryForList("""
                SELECT state FROM grant_review_campaigns
                WHERE (id, issuer, org_id, active_attempt) = (?, ?, ?, ?) FOR UPDATE
                """, String.class, campaignId, member.issuer(), member.org(), member.activeAttempt());
        if (states.isEmpty()) throw new AccessDeniedException("Grant review campaign is unavailable.");
        if (expectedState != null && !expectedState.equals(states.getFirst())) throw new IllegalStateException("Grant review campaign state has changed.");
        return states.getFirst();
    }

    private ReviewGrant reviewGrant(UUID campaignId, String grantId) {
        return db.query("""
                SELECT subject_id, environment_id, assigned_to, generation, revision,
                    (SELECT d.decision FROM grant_review_decisions d
                     WHERE (d.campaign_id, d.grant_id) = (g.campaign_id, g.grant_id)
                     ORDER BY d.id DESC LIMIT 1) AS decision
                FROM grant_review_grants g WHERE campaign_id = ? AND grant_id = ?
                """, (rs, row) -> new ReviewGrant(rs.getString("subject_id"), rs.getString("environment_id"),
                        rs.getString("assigned_to"), rs.getString("decision"), rs.getLong("generation"), rs.getLong("revision")),
                campaignId, grantId).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Grant is outside the campaign evidence."));
    }

    private static void requireOpen(ReviewGrant grant) {
        if (Decision.KEEP.name().equals(grant.decision()) || Decision.REMOVE.name().equals(grant.decision())) {
            throw new IllegalStateException("This grant already has a final decision.");
        }
    }

    private void setState(UUID campaignId, String state) {
        db.update("UPDATE grant_review_campaigns SET state = ? WHERE id = ?", state, campaignId);
    }

    private OffsetDateTime now() {
        return utc(clock.instant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
