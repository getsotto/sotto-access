package uk.co.getsotto.access.requests;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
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
import uk.co.getsotto.access.sotto.ConnectionApi.ReviewerThreshold;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RenewalRequests {
    private static final int PAGE_SIZE = 12;
    static final int MAX_RECORDED_VOTES = 50;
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

    record Intake(String label, Long generation, Long revision, Instant currentEnd, UUID openId,
                  boolean canSubmit, RequestReviewPolicy reviewPolicy) {
        Intake(String label, Long generation, Long revision, Instant currentEnd, UUID openId, boolean canSubmit) {
            this(label, generation, revision, currentEnd, openId, canSubmit, RequestReviewPolicy.DEFAULT);
        }
    }
    record Entry(UUID id, String label, String requester, int recordedApprovals, int reviewerThreshold) {
        Entry(UUID id, String label, String requester) { this(id, label, requester, 0, 1); }
    }
    record QueuePage(List<Entry> entries, boolean hasNext) {}
    record Vote(String reviewer, Instant at, Instant end) {}
    record Event(String state, String actor, Instant at) {}
    record Detail(String org, String environment, String label, String requester, String state,
                  long generation, long revision, Instant currentEnd, Instant requestedEnd, Instant approvedEnd,
                  UUID predecessorId, URI environmentUrl, boolean mine, boolean canReview, boolean canWithdraw,
                  List<Event> history, String observedStatus, Long observedGeneration, Long observedRevision,
                  Instant observedEnd, boolean approvalElapsed, RequestReviewPolicy reviewPolicy, List<Vote> votes,
                  Instant myVotedEnd) {
        public boolean voteLimitReached() {
            return reviewPolicy.reviewerGroupId() == null && votes.size() >= MAX_RECORDED_VOTES;
        }

        Detail(String org, String environment, String label, String requester, String state,
               long generation, long revision, Instant currentEnd, Instant requestedEnd, Instant approvedEnd,
               UUID predecessorId, URI environmentUrl, boolean mine, boolean canReview, boolean canWithdraw,
               List<Event> history, String observedStatus, Long observedGeneration, Long observedRevision,
               Instant observedEnd, boolean approvalElapsed, RequestReviewPolicy reviewPolicy) {
            this(org, environment, label, requester, state, generation, revision, currentEnd, requestedEnd, approvedEnd,
                    predecessorId, environmentUrl, mine, canReview, canWithdraw, history, observedStatus,
                    observedGeneration, observedRevision, observedEnd, approvalElapsed, reviewPolicy, List.of(), null);
        }

        Detail(String org, String environment, String label, String requester, String state,
               long generation, long revision, Instant currentEnd, Instant requestedEnd, Instant approvedEnd,
               UUID predecessorId, URI environmentUrl, boolean mine, boolean canReview, boolean canWithdraw,
               List<Event> history) {
            this(org, environment, label, requester, state, generation, revision, currentEnd, requestedEnd, approvedEnd,
                    predecessorId, environmentUrl, mine, canReview, canWithdraw, history, null, null, null, null, false, RequestReviewPolicy.DEFAULT, List.of(), null);
        }
    }
    private record Publication(String label, long version, boolean published) {}
    private record Renewal(UUID id, String org, String env, String requester, String state, long generation, long revision,
                           Instant currentEnd, Instant requestedEnd, UUID predecessor, Evidence evidence, RequestReviewPolicy reviewPolicy) {}
    private record Evidence(String status, Long generation, Long revision, Instant end) {}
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
        var reviewPolicy = RequestReviewPolicy.latest(db, issuer, org, env);
        boolean canSubmit = intakeEnabled && policy.submit() && open == null && renewable;
        if (canSubmit && reviewPolicy.reviewerGroupId() != null) {
            var members = groupMembers(org, reviewPolicy.reviewerGroupId(), false);
            canSubmit = groupAvailability(member, env, actor.userId(), reviewPolicy, members) == ReviewerThreshold.SUFFICIENT;
        }
        return new Intake(publication.label(), grant.generation(), grant.deadlineRevision(), grant.deadlineAt(),
                open, canSubmit, reviewPolicy);
    }

    UUID submit(SottoIdentity actor, String org, String env, Instant requestedEnd) {
        return submit(actor, org, env, requestedEnd, null, null, null);
    }

    UUID submit(SottoIdentity actor, String org, String env, Instant requestedEnd, long generation, long revision) {
        return submit(actor, org, env, requestedEnd, Long.valueOf(generation), Long.valueOf(revision), null);
    }

    UUID submit(SottoIdentity actor, String org, String env, Instant requestedEnd, long generation, long revision,
            long policyVersion) {
        return submit(actor, org, env, requestedEnd, Long.valueOf(generation), Long.valueOf(revision), Long.valueOf(policyVersion));
    }

    private UUID submit(SottoIdentity actor, String org, String env, Instant requestedEnd, Long generation, Long revision,
            Long policyVersion) {
        Member member = member(actor, org);
        var policy = policy(actor, member);
        require(policy.readHistory() && policy.submit());
        Publication original = publication(org, env, false);
        if (!original.published()) throw new AccessRequests.Missing();
        var grant = observe(member, env, actor.userId());
        if (!intakeEnabled) throw new Invalid("New renewal requests are paused.");
        var end = timestamp(requestedEnd);
        var checkedPolicy = RequestReviewPolicy.latest(db, issuer, org, env);
        var checkedMembers = groupMembers(org, checkedPolicy.reviewerGroupId(), false);
        var availability = checkedMembers != null && open(org, env, actor.userId()) == null
                ? groupAvailability(member, env, actor.userId(), checkedPolicy, checkedMembers) : null;
        return transaction.execute(tx -> {
            connections.lockActive(member);
            Publication current = publication(org, env, true);
            if (!current.published() || current.version() != original.version()) throw new AccessRequests.Missing();
            if (generation != null && (!Objects.equals(generation, grant.generation())
                    || !Objects.equals(revision, grant.deadlineRevision()))) {
                throw new Invalid("The temporary grant changed. Review its current deadline before submitting.");
            }
            var reviewPolicy = RequestReviewPolicy.latest(db, issuer, org, env);
            if (policyVersion != null && policyVersion != reviewPolicy.formVersion()) {
                throw new RequestReviewPolicy.Changed();
            }
            UUID existing = open(org, env, actor.userId());
            if (existing != null) return existing;
            var now = databaseNow();
            if (!renewable(grant, now.toInstant())) throw new Invalid("A current temporary grant is required to request a renewal.");
            requireExtension(end, storageInstant(grant.deadlineAt()), now);
            if (reviewPolicy.reviewerGroupId() != null) {
                if (!reviewPolicy.equals(checkedPolicy)) throw new RequestReviewPolicy.Changed();
                if (availability == ReviewerThreshold.INSUFFICIENT) {
                    throw new Invalid("The reviewer group cannot currently meet this renewal’s approval threshold.");
                }
                if (availability != ReviewerThreshold.SUFFICIENT
                        || !checkedMembers.equals(groupMembers(org, reviewPolicy.reviewerGroupId(), true))) {
                    throw new MetadataUnavailable();
                }
            }
            UUID id = UUID.randomUUID();
            int inserted = db.update("""
                    INSERT INTO access_renewal_requests (id, issuer, org_id, env_id, requester_id, predecessor_request_id,
                        grant_generation, deadline_revision, grant_end_at, requested_end_at, opened_at, review_policy_version)
                    VALUES (?, ?, ?, ?, ?, (SELECT id FROM access_requests
                        WHERE issuer = ? AND org_id = ? AND env_id = ? AND requester_id = ? AND tracked_grant_generation = ?
                        ORDER BY id LIMIT 1), ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (issuer, org_id, env_id, requester_id) WHERE state IN ('Pending', 'Approved') DO NOTHING
                    """, id, issuer, org, env, actor.userId(), issuer, org, env, actor.userId(), grant.generation(),
                    grant.generation(), grant.deadlineRevision(), timestamp(grant.deadlineAt()), end, now, reviewPolicy.version());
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
                    SELECT r.id, p.label, r.requester_id,
                        (SELECT count(*) FROM renewal_reviewer_votes v WHERE v.renewal_id = r.id),
                        COALESCE(policy.reviewer_threshold, 1)
                    FROM access_renewal_requests r
                    JOIN environment_publications p USING (issuer, org_id, env_id)
                    LEFT JOIN environment_review_policies policy ON (policy.issuer, policy.org_id, policy.env_id, policy.version)
                        = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                    WHERE r.issuer = ? AND r.org_id = ? AND p.published AND r.state = 'Pending' AND r.requester_id <> ?
                    """ + " AND " + ReviewerGroupRouting.visibleToReviewer("policy.reviewer_group_id") + "\n" + """
                    ORDER BY r.opened_at, r.id LIMIT ? OFFSET ?
                    """, (rs, row) -> new Entry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5)),
                    issuer, org, actor.userId(), actor.userId(), PAGE_SIZE + 1, (long) (page - 1) * PAGE_SIZE);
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
            if (!mine && !row.state().equals("Approved") && !inReviewGroup(row, actor.userId())) throw new AccessRequests.Missing();
            Instant approvedEnd = approvedEnd(id);
            boolean approvalElapsed = row.state().equals("Approved") && approvedEnd != null
                    && !approvedEnd.isAfter(databaseNow().toInstant());
            var history = db.query("""
                    SELECT state, actor_id, recorded_at FROM renewal_history WHERE renewal_id = ? ORDER BY id
                    """, (rs, index) -> new Event(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()), id);
            var votes = votes(id);
            Instant myVotedEnd = votes.stream().filter(vote -> vote.reviewer().equals(actor.userId()))
                    .map(Vote::end).findFirst().orElse(null);
            URI environment = URI.create(issuer).resolve("/app/orgs/" + row.org() + "/environments/" + row.env());
            return new Detail(row.org(), row.env(), publication.label(), row.requester(), row.state(), row.generation(),
                    row.revision(), row.currentEnd(), row.requestedEnd(), approvedEnd, row.predecessor(),
                    environment, mine, !mine && publication.published() && policy.review() && row.state().equals("Pending"),
                    mine && policy.withdrawOwn() && AccessRequests.Action.WITHDRAW.accepts(row.state()), history,
                    row.evidence().status(), row.evidence().generation(), row.evidence().revision(), row.evidence().end(),
                    approvalElapsed, row.reviewPolicy(), votes, myVotedEnd);
        });
    }

    static final class ApprovalCheckUnavailable extends RuntimeException {}

    private record ApprovalCheck(OffsetDateTime end, List<String> candidates) {}

    boolean act(SottoIdentity actor, UUID id, AccessRequests.Action action, Instant approvedEnd) {
        Renewal ref = lookup(id, false);
        Member member = member(actor, ref.org());
        boolean mine = ref.requester().equals(actor.userId());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new AccessRequests.Missing();
        if (mine != (action == AccessRequests.Action.WITHDRAW)) throw new AccessDeniedException("Action unavailable to this person");
        var policy = policy(actor, member);
        require(action == AccessRequests.Action.WITHDRAW ? policy.withdrawOwn() : policy.review());
        boolean grouped = ref.reviewPolicy().reviewerGroupId() != null;
        if (!mine && !inReviewGroup(ref, actor.userId())) throw new AccessRequests.Missing();
        if (!action.accepts(ref.state())) return false;
        if (!mine && (grouped || action == AccessRequests.Action.DECLINE && ref.reviewPolicy().reviewerThreshold() > 1)) {
            switch (connections.reviewerThreshold(ref.org(), member.activeAttempt(), ref.env(), ref.requester(),
                    1, List.of(actor.userId()))) {
                case INSUFFICIENT -> throw new AccessRequests.EligibilityDenied();
                case TEMPORARILY_UNKNOWN -> throw new MetadataUnavailable();
                case SUFFICIENT -> { }
            }
        }
        boolean approving = action == AccessRequests.Action.APPROVE;
        var grant = approving ? observe(member, ref.env(), ref.requester()) : null;
        var check = transaction.execute(tx -> {
            connections.lockActive(member);
            Publication publication = publication(ref.org(), ref.env(), true);
            Renewal row = lookup(id, true);
            if (!action.accepts(row.state()) || !publication.published() && action != AccessRequests.Action.WITHDRAW) {
                return null;
            }
            var group = mine ? null : groupMembers(row.org(), row.reviewPolicy().reviewerGroupId(), true);
            if (group != null && !group.contains(actor.userId())) throw new AccessRequests.Missing();
            var now = databaseNow();
            if (!approving) {
                return transition(row, action.outcome, actor.userId(), now, null, null)
                        ? new ApprovalCheck(null, List.of()) : null;
            }
            if (!baseline(row, grant) || !renewable(grant, now.toInstant())) {
                throw new Invalid("The temporary grant changed or is no longer available for renewal.");
            }
            var recorded = votes(id);
            var existing = recorded.stream().filter(vote -> vote.reviewer().equals(actor.userId()))
                    .findFirst().orElse(null);
            var end = timestamp(existing == null ? approvedEnd : existing.end());
            requireExtension(end, row.currentEnd(), now);
            if (existing == null) {
                if (!grouped && recorded.size() >= MAX_RECORDED_VOTES) {
                    throw new Invalid("This renewal has reached its vote limit. The requester can withdraw and submit a new renewal.");
                }
                db.update("""
                        INSERT INTO renewal_reviewer_votes (renewal_id, reviewer_id, approved_at, approved_end_at)
                        VALUES (?, ?, ?, ?)
                        """, id, actor.userId(), now, end);
            }
            if (!grouped && row.reviewPolicy().reviewerThreshold() == 1) {
                return transition(row, action.outcome, actor.userId(), now, end, null)
                        ? new ApprovalCheck(null, List.of()) : null;
            }
            var candidates = votes(id).stream().filter(vote -> vote.end().equals(end.toInstant()))
                    .map(Vote::reviewer).filter(reviewer -> group == null || group.contains(reviewer)).toList();
            return new ApprovalCheck(end, candidates);
        });
        if (check == null) return false;
        int threshold = ref.reviewPolicy().reviewerThreshold();
        if (check.candidates().size() < threshold) return true;
        ReviewerThreshold eligibility;
        try {
            eligibility = connections.reviewerThreshold(ref.org(), member.activeAttempt(), ref.env(), ref.requester(),
                    threshold, check.candidates());
        } catch (MetadataUnavailable unavailable) {
            throw new ApprovalCheckUnavailable();
        }
        return switch (eligibility) {
            case INSUFFICIENT -> true;
            case TEMPORARILY_UNKNOWN -> throw new ApprovalCheckUnavailable();
            case SUFFICIENT -> finaliseApproval(member, ref, actor.userId(), check);
        };
    }

    private boolean finaliseApproval(Member member, Renewal ref, String reviewer, ApprovalCheck check) {
        var end = check.end();
        var grant = observe(member, ref.env(), ref.requester());
        return transaction.execute(tx -> {
            connections.lockActive(member);
            Publication publication = publication(ref.org(), ref.env(), true);
            Renewal row = lookup(ref.id(), true);
            if (!row.state().equals("Pending") || !publication.published()) return false;
            var groupId = row.reviewPolicy().reviewerGroupId();
            if (groupId != null) {
                var members = groupMembers(row.org(), groupId, true);
                if (!members.contains(reviewer) || !members.containsAll(check.candidates())) return true;
            }
            var now = databaseNow();
            if (!baseline(row, grant) || !renewable(grant, now.toInstant())) {
                throw new Invalid("The temporary grant changed or is no longer available for renewal.");
            }
            requireExtension(end, row.currentEnd(), now);
            return transition(row, "Approved", reviewer, now, end, null);
        });
    }

    private ReviewerThreshold groupAvailability(Member member, String env, String requester, RequestReviewPolicy policy,
            List<String> members) {
        var candidates = members.stream().filter(id -> !id.equals(requester)).toList();
        if (candidates.size() < policy.reviewerThreshold()) return ReviewerThreshold.INSUFFICIENT;
        return connections.reviewerThreshold(member.org(), member.activeAttempt(), env, requester,
                policy.reviewerThreshold(), candidates);
    }

    private boolean inReviewGroup(Renewal row, String reviewer) {
        var groupId = row.reviewPolicy().reviewerGroupId();
        return groupId == null || groupMembers(row.org(), groupId, false).contains(reviewer);
    }

    private List<String> groupMembers(String org, UUID group, boolean lock) {
        return ReviewerGroupRouting.members(db, issuer, org, group, lock);
    }

    private List<Vote> votes(UUID id) {
        return db.query("""
                SELECT reviewer_id, approved_at, approved_end_at FROM renewal_reviewer_votes
                WHERE renewal_id = ? ORDER BY approved_at, reviewer_id
                """, (rs, index) -> new Vote(rs.getString(1), instant(rs.getTimestamp(2)),
                        instant(rs.getTimestamp(3))), id);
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
        Evidence evidence = null;
        if (known) {
            evidence = new Evidence(statusName(grant.status()), grant.generation(), grant.deadlineRevision(),
                    storageInstant(grant.deadlineAt()));
        } else {
            var presence = connections.checkGrant(row.org(), row.env(), row.requester());
            if (!check.activeAttempt().equals(presence.activeAttempt())) return;
            if (presence.status() == GrantStatus.ABSENT || presence.status() == GrantStatus.REQUESTER_LEFT) {
                evidence = new Evidence(statusName(presence.status()), null, null, null);
            }
        }
        Evidence confirmed = evidence;
        transaction.executeWithoutResult(tx -> {
            if (!Boolean.TRUE.equals(db.query("""
                    SELECT 1 FROM available_organisation_connections
                    WHERE issuer = ? AND org_id = ? AND active_attempt = ? AND NOT purge_confirmed FOR SHARE
                    """, (ResultSet rs) -> rs.next(), issuer, row.org(), check.activeAttempt()))) return;
            Publication publication = publication(row.org(), row.env(), true);
            Renewal current = lookup(id, true);
            if (!current.state().equals("Pending") && !current.state().equals("Approved")) return;
            if (!publication.published()) {
                transition(current, "Closed", null, databaseNow(), null, null);
                return;
            }
            if (confirmed == null) return;
            if (!known) {
                transition(current, "Superseded", null, databaseNow(), null, confirmed);
                return;
            }
            Instant approved = current.state().equals("Approved") ? approvedEnd(id) : null;
            String state = null;
            boolean newerDeadline = dated(grant) && grant.deadlineRevision() != null && grant.deadlineRevision() > row.revision();
            if (approved != null && sameGeneration && newerDeadline && approved.equals(confirmed.end())) {
                state = "Fulfilled";
            } else if (!sameGeneration || grant.status() == DeadlineStatus.REMOVED || grant.status() == DeadlineStatus.PERMANENT
                    || newerDeadline) {
                state = "Superseded";
            }
            if (state != null) transition(current, state, null, databaseNow(), null, confirmed);
        });
    }

    private boolean transition(Renewal row, String state, String actor, OffsetDateTime now, OffsetDateTime approvedEnd,
            Evidence evidence) {
        var observation = evidence == null ? row.evidence() : evidence;
        int changed = db.update("""
                UPDATE access_renewal_requests
                SET state = ?, observed_status = ?, observed_generation = ?, observed_revision = ?, observed_end_at = ?
                WHERE issuer = ? AND id = ? AND state = ?
                """, state, observation.status(), observation.generation(), observation.revision(),
                timestamp(observation.end()), issuer, row.id(), row.state());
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
                    r.grant_end_at, r.requested_end_at, r.predecessor_request_id,
                    r.observed_status, r.observed_generation, r.observed_revision, r.observed_end_at, p.version, p.review_instructions, p.reviewer_threshold, p.reviewer_group_id
                FROM access_renewal_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                LEFT JOIN environment_review_policies p ON (p.issuer, p.org_id, p.env_id, p.version)
                    = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                WHERE r.issuer = ? AND r.id = ? AND NOT c.purge_confirmed
                """ + (lock ? "FOR UPDATE OF r" : ""), rs -> {
                    if (!rs.next()) return null;
                    return new Renewal(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getLong(6), rs.getLong(7), rs.getTimestamp(8).toInstant(),
                            rs.getTimestamp(9).toInstant(), rs.getObject(10, UUID.class),
                            new Evidence(rs.getString(11), rs.getObject(12, Long.class), rs.getObject(13, Long.class),
                                    instant(rs.getTimestamp(14))), RequestReviewPolicy.readWithGroup(rs, 15));
                }, issuer, id);
        if (row == null) throw new AccessRequests.Missing();
        return row;
    }

    private Instant approvedEnd(UUID id) {
        return db.query("""
                SELECT approved_end_at FROM renewal_history WHERE renewal_id = ? AND state = 'Approved'
                """, rs -> rs.next() ? instant(rs.getTimestamp(1)) : null, id);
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
                && grant.deadlineRevision() != null && grant.deadlineAt() != null && storageInstant(grant.deadlineAt()).isAfter(now);
    }

    private static boolean baseline(Renewal row, DeadlineObservation grant) {
        return Objects.equals(grant.generation(), row.generation()) && Objects.equals(grant.deadlineRevision(), row.revision())
                && row.currentEnd().equals(storageInstant(grant.deadlineAt()));
    }

    private static void requireExtension(OffsetDateTime end, Instant current, OffsetDateTime now) {
        if (end == null || end.getYear() > 9999 || !end.isAfter(now) || !end.toInstant().isAfter(current))
            throw new Invalid("Choose a future deadline after the grant’s current deadline.");
    }

    private OffsetDateTime databaseNow() {
        return db.queryForObject("SELECT clock_timestamp()", (rs, row) -> rs.getObject(1, OffsetDateTime.class).truncatedTo(ChronoUnit.MICROS));
    }

    private static String statusName(Enum<?> status) {
        return status.name().toLowerCase(Locale.ROOT);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Instant storageInstant(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime timestamp(Instant end) {
        if (end == null) return null;
        try {
            return storageInstant(end).atOffset(ZoneOffset.UTC);
        } catch (java.time.DateTimeException invalid) {
            throw new Invalid("Choose a valid renewal deadline.");
        }
    }
}
