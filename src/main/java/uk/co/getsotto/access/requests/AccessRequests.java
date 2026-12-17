package uk.co.getsotto.access.requests;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.ConnectionApi.ReviewerThreshold;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class AccessRequests {
    private static final int MAX_REVIEWER_VOTES = 50;
    private static final Eligibility SELF_HOSTED = new Eligibility(true, true, true, true);
    private static final String SCOPED_REQUESTS = """
            FROM access_requests r JOIN available_organisation_connections c USING (issuer, org_id)
            """;
    private static final String ORGANISATION_SCOPE = "r.issuer = ? AND r.org_id = ? AND c.active_attempt = ?";
    private static final String OWN_REQUEST = "r.requester_id = ?";
    private static final String OTHER_REQUEST = "r.requester_id <> ?";
    private static final String OPEN_REQUEST = "r.state IN ('Pending', 'Approved')";
    private static final String UNEXPIRED_APPROVAL = """
            NOT EXISTS (SELECT FROM request_history elapsed WHERE elapsed.request_id = r.id
                        AND elapsed.state = 'Approved' AND elapsed.approved_end_at <= statement_timestamp())
            """;
    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    AccessRequests(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
    }

    private record Target(String issuer, String org, String env, String requester) {}
    record Open(UUID id, String state) {}
    record Page(String label, Open open, boolean grantPresent, boolean reviewerAvailable,
                URI environmentUrl, URI membersUrl, String problem, boolean submissionAllowed,
                boolean temporaryAvailable, RequestReviewPolicy reviewPolicy) {
        Page(String label, Open open, boolean grantPresent, boolean reviewerAvailable, URI environmentUrl,
             URI membersUrl, String problem, boolean submissionAllowed, boolean temporaryAvailable) {
            this(label, open, grantPresent, reviewerAvailable, environmentUrl, membersUrl, problem, submissionAllowed,
                    temporaryAvailable, RequestReviewPolicy.DEFAULT);
        }
        Page(String label, Open open, boolean grantPresent, boolean reviewerAvailable, URI environmentUrl,
             URI membersUrl, String problem, boolean submissionAllowed) {
            this(label, open, grantPresent, reviewerAvailable, environmentUrl, membersUrl, problem, submissionAllowed, false);
        }
        public boolean canSubmit() { return submissionAllowed && open == null && !grantPresent && reviewerAvailable; }
    }
    record Request(String label, String requester, String reason, String state, RequestReviewPolicy reviewPolicy) {
        Request(String label, String requester, String reason, String state) {
            this(label, requester, reason, state, RequestReviewPolicy.DEFAULT);
        }
    }
    record Event(String state, String actor, Instant at, String closureReason, String declineNote) {}
    record Temporary(Instant requestedEnd, Instant approvedEnd, String status, Instant recordedEnd) {}
    record Vote(String reviewer, Instant at, Instant approvedEnd) {}
    record ReviewProgress(int required, List<Vote> votes, boolean grouped) {
        public String limitGuidance() {
            return !grouped && votes.size() >= MAX_REVIEWER_VOTES
                    ? "This request has reached the approval vote limit. If it cannot be finalised, withdraw and submit again."
                    : null;
        }

        public String deadlineGuidance() {
            return votes.stream().map(Vote::approvedEnd).distinct().count() > 1
                    ? "Reviewers chose different end times. If too few reviewers can still agree on one end time, withdraw and submit again."
                    : null;
        }
    }
    record Detail(Request request, List<Event> history, boolean mine, boolean needsReviewer, URI environmentUrl,
                  URI membersUrl, Eligibility eligibility, String org, String environmentId,
                  Temporary temporary, boolean temporaryAvailable, boolean approvalElapsed, ReviewProgress reviewProgress) {
        Detail(Request request, List<Event> history, boolean mine, boolean needsReviewer, URI environmentUrl,
               URI membersUrl, Eligibility eligibility, String org, String environmentId,
               Temporary temporary, boolean temporaryAvailable, boolean approvalElapsed) {
            this(request, history, mine, needsReviewer, environmentUrl, membersUrl, eligibility, org, environmentId,
                    temporary, temporaryAvailable, approvalElapsed, null);
        }
        Detail(Request request, List<Event> history, boolean mine, boolean needsReviewer, URI environmentUrl,
               URI membersUrl, Eligibility eligibility, String org, String environmentId,
               Temporary temporary, boolean temporaryAvailable) {
            this(request, history, mine, needsReviewer, environmentUrl, membersUrl, eligibility, org, environmentId,
                    temporary, temporaryAvailable, false);
        }
        Detail(Request request, List<Event> history, boolean mine, boolean needsReviewer, URI environmentUrl,
               URI membersUrl, Eligibility eligibility, String org, String environmentId) {
            this(request, history, mine, needsReviewer, environmentUrl, membersUrl, eligibility, org, environmentId,
                    null, false);
        }
        public boolean canReview() { return !mine && eligibility.review() && request.state().equals("Pending"); }
        public boolean canWithdraw() { return mine && eligibility.withdrawOwn() && Action.WITHDRAW.accepts(request.state()); }
        public boolean canReviewNext() {
            return !mine && eligibility.review() && history.stream().anyMatch(event ->
                    event.state().equals(Action.APPROVE.outcome) || event.state().equals(Action.DECLINE.outcome));
        }
    }
    record Position(Instant submittedAt, UUID id) {}
    record QueueEntry(UUID id, String label, String requester, Instant submittedAt, Instant approvedAt,
                      long approvalCount, int requiredApprovals) {
        QueueEntry(UUID id, String label, String requester, Instant submittedAt, Instant approvedAt) {
            this(id, label, requester, submittedAt, approvedAt, approvedAt == null ? 0 : 1, 1);
        }
    }
    record QueuePage(List<QueueEntry> entries, boolean hasNext, boolean reviewAllowed) {}
    record OwnEntry(UUID id, String label, String environment, String state, Instant submittedAt) {}
    record OwnPage(List<OwnEntry> entries, boolean hasNext) {}
    record Outstanding(long pending, long awaitingGrant) {}
    record Activity(UUID request, String label, String state, Instant at) {}
    record Dashboard(Outstanding own, Outstanding review, List<Activity> activity, boolean reviewPaused, boolean canScheduleGrantReviews) {
        Dashboard(Outstanding own, Outstanding review, List<Activity> activity, boolean reviewPaused) {
            this(own, review, activity, reviewPaused, false);
        }
    }
    private record Viewer(UUID activeAttempt, boolean needsReviewer) {}
    private record Retry(UUID key, String operation, byte[] payloadHash) {}
    private record Receipt(Open response, byte[] payloadHash) {}
    private record Reference(String org, String env, String requester, String state, Instant requestedEnd) {}

    enum Action {
        APPROVE("Approved"), DECLINE("Declined"), WITHDRAW("Withdrawn");

        final String outcome;
        Action(String outcome) { this.outcome = outcome; }

        boolean accepts(String state) {
            return state.equals("Pending") || (this == WITHDRAW && state.equals("Approved"));
        }
    }
    static final class WorkflowInvalid extends RuntimeException {}
    static final class WorkflowConflict extends RuntimeException {
        private final String state;
        private final String browserPath;
        WorkflowConflict(String state) { this(state, null); }
        WorkflowConflict(String state, String browserPath) {
            this.state = state;
            this.browserPath = browserPath;
        }
        String state() { return state; }
        String browserPath() { return browserPath; }
    }

    static final class Missing extends RuntimeException {}
    static final class EligibilityDenied extends RuntimeException {}
    static final class InvalidDeclineNote extends RuntimeException {
        InvalidDeclineNote() { super("Use up to 500 characters of plain text for the decline note."); }
    }

    static final class InvalidTemporaryEnd extends RuntimeException {
        InvalidTemporaryEnd(String message) { super(message); }
    }

    private static OffsetDateTime timestamp(Instant end) {
        return end == null ? null : end.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private static boolean validEnd(OffsetDateTime end, OffsetDateTime now) {
        return end.isAfter(now) && end.getYear() <= 9999;
    }

    private OffsetDateTime databaseNow() {
        return db.queryForObject("SELECT clock_timestamp()", (rs, row) -> rs.getObject(1, OffsetDateTime.class));
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private boolean temporarySupported(String org, UUID attempt, String env, String requester) {
        try {
            return connections.temporarySupported(org, attempt, env, requester);
        } catch (MetadataUnavailable unavailable) {
            // The additional read controls temporary actions. Existing history and permanent
            // requests can still use their independently verified membership and readiness.
            return false;
        }
    }

    private Eligibility eligibility(SottoIdentity actor, String org, UUID attempt) {
        return connections.cloudPolicyEnabled() ? connections.eligibility(org, actor, attempt) : SELF_HOSTED;
    }

    private static void requireEligibility(boolean allowed) {
        if (!allowed) throw new EligibilityDenied();
    }

    Page inspect(SottoIdentity actor, String org, String env) {
        return intake(actor, org, env, false, null, null, null, null);
    }

    Page submit(SottoIdentity actor, String org, String env, String reason) {
        return submit(actor, org, env, reason, null);
    }

    Page submit(SottoIdentity actor, String org, String env, String reason, Instant requestedEnd) {
        return intake(actor, org, env, true, withLfLineBreaks(reason), null, requestedEnd, null);
    }

    Page submit(SottoIdentity actor, String org, String env, String reason, Instant requestedEnd, long policyVersion) {
        return intake(actor, org, env, true, withLfLineBreaks(reason), null, requestedEnd, policyVersion);
    }

    Open workflowSubmit(SottoIdentity actor, String org, String env, UUID key, String suppliedReason) {
        String reason = withLfLineBreaks(suppliedReason);
        if (!validShortText(reason)) throw new WorkflowInvalid();
        reason = trimNote(reason);
        Retry retry = retry(key, "submit", env, reason);
        Open prior = replaySubmission(actor, org, retry);
        if (prior != null) return prior;
        try {
            return intake(actor, org, env, true, reason, retry, null, null).open();
        } catch (Missing missing) {
            // A matching submission can commit before unpublication wins the publication lock.
            Open committed = replaySubmission(actor, org, retry);
            if (committed != null) return committed;
            throw missing;
        }
    }

    private Open replaySubmission(SottoIdentity actor, String org, Retry retry) {
        var member = connections.requireMember(org, actor);
        var policy = eligibility(actor, org, member.activeAttempt());
        requireEligibility(policy.readHistory() && policy.submit());
        return transaction.execute(tx -> {
            connections.lockActive(member);
            return replay(actor, org, retry);
        });
    }

    private Page intake(SottoIdentity actor, String org, String env, boolean submit, String reason, Retry retry, Instant requestedEnd, Long policyVersion) {
        if (!ConnectionApi.identifier(env)) throw new Missing();
        var check = connections.readiness(org, actor, env);
        var facts = check.facts().orElseThrow(Missing::new);
        var target = new Target(actor.issuer(), org, env, actor.userId());
        if (!facts.member()) throw new AccessDeniedException("Current membership required");
        var policy = eligibility(actor, org, check.activeAttempt());
        requireEligibility(policy.readHistory() && (!submit || policy.submit()));
        URI organisation = URI.create(actor.issuer()).resolve("/app/orgs/" + org + "/");

        var checkedReviewPolicy = RequestReviewPolicy.latest(db, actor.issuer(), org, env);
        var checkedMembers = ReviewerGroupRouting.members(db, actor.issuer(), org, checkedReviewPolicy.reviewerGroupId(), false);
        var candidates = checkedMembers == null ? null : checkedMembers.stream()
                .filter(id -> !id.equals(actor.userId())).toList();
        ReviewerThreshold availability = checkedReviewPolicy.usesReviewerThreshold() && retry == null
                && policy.submit() && !facts.grantPresent()
                ? reviewerThreshold(org, check.activeAttempt(), env, actor.userId(), checkedReviewPolicy.reviewerThreshold(), candidates)
                : null;
        boolean temporaryAvailable = retry == null && policy.submit() && !facts.grantPresent()
                && (checkedReviewPolicy.usesReviewerThreshold() ? availability == ReviewerThreshold.SUFFICIENT : facts.reviewerAvailable())
                && (!submit || requestedEnd != null)
                && temporarySupported(org, check.activeAttempt(), env, actor.userId());
        var proposed = timestamp(requestedEnd);

        // Finish the network checks before locking either the publication or the connection.
        return transaction.execute(tx -> {
            String label = db.query("""
                    SELECT p.label FROM environment_publications p JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE p.issuer = ? AND p.org_id = ? AND p.env_id = ? AND p.published AND c.active_attempt = ?
                    FOR SHARE OF p, c
                    """, rs -> rs.next() ? rs.getString(1) : null, actor.issuer(), org, env, check.activeAttempt());
            if (label == null) throw new Missing();
            var reviewPolicy = RequestReviewPolicy.latest(db, actor.issuer(), org, env);
            if (policyVersion != null && policyVersion != reviewPolicy.formVersion()) {
                throw new RequestReviewPolicy.Changed();
            }
            Open prior = replay(actor, org, retry);
            Open open = prior == null ? open(target, retry != null) : prior;
            boolean routed = reviewPolicy.usesReviewerThreshold();
            if (submit && retry != null && open == null && !facts.grantPresent() && routed) {
                throw new WorkflowConflict(null, "/orgs/" + org + "/environments/" + env);
            }
            var currentMembers = ReviewerGroupRouting.members(db, actor.issuer(), org, reviewPolicy.reviewerGroupId(), submit);
            boolean reviewerAvailable = routed
                    ? reviewPolicy.equals(checkedReviewPolicy) && Objects.equals(checkedMembers, currentMembers)
                        && availability == ReviewerThreshold.SUFFICIENT
                    : facts.reviewerAvailable();
            String problem = routed && !reviewerAvailable && open == null && !facts.grantPresent()
                    ? availability == ReviewerThreshold.INSUFFICIENT
                        ? "There are too few eligible reviewers to accept this request."
                        : "Reviewer availability could not be verified. Try again."
                    : null;
            if (submit && open == null && !facts.grantPresent() && reviewerAvailable) {
                if (proposed != null && !temporaryAvailable) {
                    problem = "Temporary requests are currently unavailable for this environment.";
                } else if (proposed != null && !validEnd(proposed, databaseNow())) {
                    problem = "Choose a future end time for temporary access.";
                } else if (validShortText(reason)) {
                    if (retry != null && reviewPolicy.requiresBrowser()) {
                        throw new WorkflowConflict(null, "/orgs/" + org + "/environments/" + env);
                    }
                    // A concurrent winner may already have closed by the time we can see it.
                    do {
                        open = insert(target, label, reason, retry != null, proposed, reviewPolicy.version());
                    } while (open == null);
                } else {
                    problem = "Use up to 500 characters of plain text for the reason.";
                }
            }
            if (retry != null && prior == null) {
                if (open == null) throw new WorkflowConflict(null);
                long receipts = db.queryForObject("""
                        SELECT count(*) FROM workflow_action_retries WHERE request_id = ? AND operation = 'submit'
                        """, Long.class, open.id());
                if (receipts >= 8) throw new WorkflowConflict(open.state());
                remember(actor, org, retry, open);
            }
            return new Page(label, open, facts.grantPresent(), reviewerAvailable,
                    organisation.resolve("environments/" + env), organisation.resolve("members"), problem, policy.submit(), temporaryAvailable && reviewerAvailable, reviewPolicy);
        });
    }

    private static boolean validShortText(String text) {
        return text == null || (text.codePointCount(0, text.length()) <= 500 && text.codePoints().noneMatch(
                c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'));
    }

    // Browsers submit each textarea line break as CRLF, which would otherwise count as two characters.
    private static String withLfLineBreaks(String text) {
        return text == null ? null : text.replace("\r\n", "\n").replace('\r', '\n');
    }

    private Open open(Target target, boolean workflow) {
        return db.query("""
                SELECT id, state FROM access_requests WHERE issuer = ? AND org_id = ? AND env_id = ?
                AND requester_id = ? AND state IN ('Pending', 'Approved')
                """ + (workflow ? "FOR UPDATE" : "FOR SHARE"), rs -> rs.next() ? new Open(rs.getObject(1, UUID.class), rs.getString(2)) : null,
                target.issuer(), target.org(), target.env(), target.requester());
    }

    private Open insert(Target target, String label, String reason, boolean workflow, OffsetDateTime requestedEnd, Long reviewPolicyVersion) {
        UUID id = UUID.randomUUID();
        int added = db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, reason, state, requested_end_at, review_policy_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'Pending', ?, ?) ON CONFLICT (issuer, org_id, env_id, requester_id)
                WHERE state IN ('Pending', 'Approved') DO NOTHING
                """, id, target.issuer(), target.org(), target.env(), target.requester(), label, trimNote(reason), requestedEnd, reviewPolicyVersion);
        if (added == 0) {
            // A new statement sees the concurrent winner after its transaction commits.
            return open(target, workflow);
        }
        db.update("""
                INSERT INTO request_history (request_id, state, actor_id, recorded_at, client_source)
                VALUES (?, 'Pending', ?, clock_timestamp(), ?)
                """, id, target.requester(), workflow ? "workflow_api" : null);
        return new Open(id, "Pending");
    }

    private Reference reference(SottoIdentity actor, UUID id) {
        var ref = db.query("""
                SELECT org_id, env_id, requester_id, state, requested_end_at FROM access_requests JOIN available_organisation_connections USING (issuer, org_id)
                WHERE issuer = ? AND id = ?
                """,
                rs -> rs.next() ? new Reference(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), instant(rs.getTimestamp(5))) : null,
                actor.issuer(), id);
        if (ref == null) throw new Missing();
        return ref;
    }

    private Member memberForRequest(SottoIdentity actor, String org) {
        try {
            return connections.requireMember(org, actor);
        } catch (AccessDeniedException denied) {
            throw new Missing();
        }
    }

    boolean act(SottoIdentity actor, UUID id, Action action, String declineNote) {
        return act(actor, id, action, declineNote, null);
    }

    boolean act(SottoIdentity actor, UUID id, Action action, String declineNote, Instant approvedEnd) {
        return transition(actor, id, action, declineNote, null, null, approvedEnd) != null;
    }

    Open workflowAct(SottoIdentity actor, UUID id, UUID key, Action action, String expectedState, String note) {
        if (!"Pending".equals(expectedState) && !"Approved".equals(expectedState)) throw new WorkflowInvalid();
        if (action != Action.DECLINE && note != null) throw new WorkflowInvalid();
        String normalised = action == Action.DECLINE ? validateDeclineNote(note) : null;
        return transition(actor, id, action, normalised, expectedState,
                retry(key, action.name().toLowerCase(Locale.ROOT), id.toString(), expectedState, normalised), null);
    }

    private RequestReviewPolicy pinnedReviewPolicy(UUID request) {
        return db.query("""
                SELECT p.version, p.review_instructions, p.reviewer_threshold, p.reviewer_group_id
                FROM access_requests r LEFT JOIN environment_review_policies p
                ON (p.issuer, p.org_id, p.env_id, p.version) = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                WHERE r.id = ?
                """, rs -> rs.next() ? RequestReviewPolicy.readWithGroup(rs, 1) : RequestReviewPolicy.DEFAULT, request);
    }

    private ReviewerThreshold reviewerThreshold(String org, UUID attempt, String env, String requester,
                                                int required, List<String> candidates) {
        try {
            return connections.reviewerThreshold(org, attempt, env, requester, required, candidates);
        } catch (MetadataUnavailable unavailable) {
            return ReviewerThreshold.TEMPORARILY_UNKNOWN;
        }
    }

    private List<Vote> votes(UUID request) {
        return db.query("""
                SELECT reviewer_id, approved_at, approved_end_at
                FROM access_reviewer_votes WHERE request_id = ? ORDER BY approved_at, reviewer_id
                """, (rs, row) -> new Vote(rs.getString(1), instant(rs.getTimestamp(2)), instant(rs.getTimestamp(3))), request);
    }

    private boolean recordVote(UUID request, String reviewer, OffsetDateTime at, OffsetDateTime end) {
        return db.update("""
                INSERT INTO access_reviewer_votes (request_id, reviewer_id, approved_at, approved_end_at)
                VALUES (?, ?, ?, ?) ON CONFLICT (request_id, reviewer_id) DO NOTHING
                """, request, reviewer, at, end) == 1;
    }

    private boolean hasQuorum(UUID request, Member member, Reference ref, int required, Instant agreedEnd, List<String> groupMembers) {
        List<String> candidates = votes(request).stream()
                .filter(vote -> Objects.equals(vote.approvedEnd(), agreedEnd))
                .map(Vote::reviewer)
                .filter(id -> groupMembers == null || groupMembers.contains(id)).toList();
        return candidates.size() >= required && candidates.size() <= MAX_REVIEWER_VOTES
                && reviewerThreshold(ref.org(), member.activeAttempt(), ref.env(), ref.requester(), required, candidates)
                    == ReviewerThreshold.SUFFICIENT;
    }

    private Open transition(SottoIdentity actor, UUID id, Action action, String note, String expectedState, Retry retry, Instant approvedEnd) {
        var ref = reference(actor, id);
        Member member = memberForRequest(actor, ref.org());
        boolean mine = ref.requester().equals(actor.userId());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new Missing();
        if (mine != (action == Action.WITHDRAW)) throw new AccessDeniedException("Action unavailable to this person");
        var policy = eligibility(actor, ref.org(), member.activeAttempt());
        requireEligibility(action == Action.WITHDRAW ? policy.withdrawOwn() : policy.review());
        var approved = timestamp(approvedEnd);
        boolean temporaryApproval = action == Action.APPROVE && ref.requestedEnd() != null;
        boolean temporaryAvailable = temporaryApproval && approved != null && action.accepts(ref.state())
                && temporarySupported(ref.org(), member.activeAttempt(), ref.env(), ref.requester());

        return transaction.execute(tx -> {
            if (retry != null) connections.lockActive(member);
            Open prior = replay(actor, ref.org(), retry);
            if (prior != null) return prior;
            // Reconnects invalidate the role check. Competing decisions must see the winning request state.
            String state = db.query("""
                    SELECT r.state FROM access_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE r.id = ? AND r.issuer = ? AND r.org_id = ? AND r.requester_id = ? AND c.active_attempt = ?
                    FOR SHARE OF c FOR UPDATE OF r
                    """, rs -> rs.next() ? rs.getString(1) : null, id, member.issuer(), member.org(), ref.requester(), member.activeAttempt());
            if (state == null) throw new Missing();
            if (expectedState != null && !expectedState.equals(state)) throw new WorkflowConflict(state);
            if (!action.accepts(state)) {
                if (retry != null) throw new WorkflowConflict(state);
                return null;
            }
            var reviewPolicy = action == Action.WITHDRAW ? RequestReviewPolicy.DEFAULT : pinnedReviewPolicy(id);
            var groupMembers = ReviewerGroupRouting.members(db, member.issuer(), member.org(), reviewPolicy.reviewerGroupId(), true);
            requireEligibility(groupMembers == null || groupMembers.contains(actor.userId()));
            if (retry != null && (temporaryApproval || reviewPolicy.requiresBrowser())) {
                throw new WorkflowConflict(state, "/requests/" + id);
            }
            boolean multi = reviewPolicy.reviewerThreshold() > 1;
            if (groupMembers != null || (multi && action == Action.DECLINE)) {
                requireEligibility(reviewerThreshold(ref.org(), member.activeAttempt(), ref.env(), ref.requester(),
                        1, List.of(actor.userId())) == ReviewerThreshold.SUFFICIENT);
            }
            OffsetDateTime decisionAt = null;
            if (temporaryApproval) {
                if (approved == null) throw new InvalidTemporaryEnd("Choose an end time before approving temporary access.");
                if (!temporaryAvailable) throw new InvalidTemporaryEnd("Temporary approval is currently unavailable for this environment.");
                decisionAt = databaseNow();
                if (!validEnd(approved, decisionAt)) throw new InvalidTemporaryEnd("Choose a future end time before approving.");
            } else if (approved != null) {
                throw new InvalidTemporaryEnd("An approved end time requires a temporary access request.");
            }
            String declineNote = action == Action.DECLINE ? validateDeclineNote(note) : null;
            if (action == Action.APPROVE) {
                if (decisionAt == null) decisionAt = databaseNow();
                if (multi) {
                    var existing = votes(id);
                    var ownVote = existing.stream().filter(vote -> vote.reviewer().equals(actor.userId())).findFirst();
                    Instant end = approved == null ? null : approved.toInstant();
                    if (ownVote.isPresent() && !Objects.equals(ownVote.get().approvedEnd(), end)) return null;
                    if (ownVote.isEmpty() && groupMembers == null && existing.size() >= MAX_REVIEWER_VOTES) return null;
                    boolean recorded = ownVote.isEmpty() && recordVote(id, actor.userId(), decisionAt, approved);
                    if (hasQuorum(id, member, ref, reviewPolicy.reviewerThreshold(), end, groupMembers)) {
                        decisionAt = databaseNow();
                        if (approved != null && !validEnd(approved, decisionAt)) return recorded ? new Open(id, state) : null;
                    } else {
                        return recorded ? new Open(id, state) : null;
                    }
                } else if (!recordVote(id, actor.userId(), decisionAt, approved)) {
                    return null;
                }
            }
            db.update("UPDATE access_requests SET state = ? WHERE id = ?", action.outcome, id);
            db.update("""
                    INSERT INTO request_history (request_id, state, actor_id, recorded_at, decline_note, client_source, approved_end_at)
                    VALUES (?, ?, ?, COALESCE(?::timestamptz, clock_timestamp()), ?, ?, ?)
                    """, id, action.outcome, actor.userId(), decisionAt, declineNote,
                    retry == null ? null : "workflow_api", approved);
            var result = new Open(id, action.outcome);
            if (retry != null) remember(actor, ref.org(), retry, result);
            return result;
        });
    }

    private static String validateDeclineNote(String supplied) {
        String note = withLfLineBreaks(supplied);
        if (note == null) return null;
        if (!validShortText(note)) throw new InvalidDeclineNote();
        return trimNote(note);
    }

    private static String trimNote(String note) {
        return note == null || note.isBlank() ? null : note.strip();
    }

    private static Retry retry(UUID key, String operation, String... values) {
        if (key == null) throw new WorkflowInvalid();
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                if (value != null) digest.update(value.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return new Retry(key, operation, digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private Open replay(SottoIdentity actor, String org, Retry retry) {
        if (retry == null) return null;
        // Hold one transaction lock for the retry key even if a concurrent use names another target.
        db.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null,
                String.join("\n", "workflow-action", actor.issuer(), org, actor.userId(), retry.operation(), retry.key().toString()));
        var receipt = db.query("""
                SELECT request_id, result_state, payload_hash FROM workflow_action_retries
                WHERE issuer = ? AND org_id = ? AND actor_id = ? AND operation = ? AND retry_key = ?
                FOR SHARE
                """, rs -> rs.next() ? new Receipt(new Open(rs.getObject(1, UUID.class), rs.getString(2)), rs.getBytes(3)) : null,
                actor.issuer(), org, actor.userId(), retry.operation(), retry.key());
        if (receipt == null) return null;
        if (!Arrays.equals(retry.payloadHash(), receipt.payloadHash())) throw new WorkflowConflict(null);
        return receipt.response();
    }

    private void remember(SottoIdentity actor, String org, Retry retry, Open result) {
        db.update("""
                INSERT INTO workflow_action_retries (issuer, org_id, actor_id, operation, retry_key,
                    payload_hash, request_id, result_state)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, actor.issuer(), org, actor.userId(), retry.operation(), retry.key(), retry.payloadHash(),
                result.id(), result.state());
    }

    QueuePage queue(SottoIdentity actor, String org, int page) {
        return queue(actor, org, page, "Pending");
    }

    QueuePage awaitingGrant(SottoIdentity actor, String org, int page) {
        return queue(actor, org, page, Action.APPROVE.outcome);
    }

    private QueuePage queue(SottoIdentity actor, String org, int page, String state) {
        return queue(actor, org, page, state, null, false);
    }

    QueuePage workflowQueue(SottoIdentity actor, String org, Position after, boolean awaitingGrant) {
        return queue(actor, org, 1, awaitingGrant ? Action.APPROVE.outcome : "Pending", after, true);
    }

    private QueuePage queue(SottoIdentity actor, String org, int page, String state, Position after, boolean workflow) {
        Member member = connections.requireMember(org, actor);
        if (!member.scope().role().isAdminOrOwner()) throw new AccessDeniedException("Reviewer role required");
        var policy = eligibility(actor, org, member.activeAttempt());
        requireEligibility(policy.readHistory());
        final int pageSize = 12;
        var parameters = pageParameters(after, page, pageSize, member.issuer(), member.org(), member.activeAttempt(),
                state, actor.userId(), actor.userId());
        var sql = """
                SELECT r.id, r.label, r.requester_id, submission.recorded_at,
                       CASE WHEN r.state = 'Approved' THEN (
                           SELECT recorded_at FROM request_history WHERE request_id = r.id AND state = 'Approved'
                           ORDER BY id DESC LIMIT 1
                       ) END,
                       (SELECT count(*) FROM access_reviewer_votes WHERE request_id = r.id),
                       COALESCE(p.reviewer_threshold, 1)
                """ + SCOPED_REQUESTS + """
                LEFT JOIN environment_review_policies p ON (p.issuer, p.org_id, p.env_id, p.version)
                    = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                JOIN LATERAL (SELECT recorded_at FROM request_history WHERE request_id = r.id ORDER BY id LIMIT 1) submission ON true
                WHERE
                """ + ORGANISATION_SCOPE + " AND r.state = ? AND " + OTHER_REQUEST
                + " AND " + UNEXPIRED_APPROVAL + " AND " + reviewOrGrantRouting()
                + seek(after, ">") + """
                ORDER BY submission.recorded_at, r.id LIMIT ? OFFSET ?
                """;
        var rows = readPage(member, workflow, () -> db.query(sql, (rs, i) -> {
                    var approval = instant(rs.getTimestamp(5));
                    int required = rs.getInt(7);
                    long count = required == 1 ? (approval == null ? 0 : 1) : rs.getLong(6);
                    return new QueueEntry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                            rs.getTimestamp(4).toInstant(), approval, count, required);
                },
                parameters));
        return new QueuePage(rows.stream().limit(pageSize).toList(), rows.size() > pageSize, policy.review());
    }

    OwnPage ownRequests(SottoIdentity actor, String org, int page, boolean completed) {
        return ownRequests(actor, org, page, completed, null, false);
    }

    OwnPage workflowOwnRequests(SottoIdentity actor, String org, Position after, boolean completed) {
        return ownRequests(actor, org, 1, completed, after, true);
    }

    private OwnPage ownRequests(SottoIdentity actor, String org, int page, boolean completed, Position after, boolean workflow) {
        Member member = connections.requireMember(org, actor);
        requireEligibility(eligibility(actor, org, member.activeAttempt()).readHistory());
        final int pageSize = 12;
        var parameters = pageParameters(after, page, pageSize, member.issuer(), member.org(), member.activeAttempt(),
                actor.userId(), completed);
        var sql = """
                SELECT r.id, r.label, r.env_id, r.state, submission.recorded_at
                """ + SCOPED_REQUESTS + """
                JOIN LATERAL (
                    SELECT recorded_at FROM request_history WHERE request_id = r.id ORDER BY id LIMIT 1
                ) submission ON true
                WHERE
                """ + ORGANISATION_SCOPE + " AND " + OWN_REQUEST
                + " AND (" + OPEN_REQUEST + ") <> ?\n" + """
                """ + seek(after, "<") + """
                ORDER BY submission.recorded_at DESC, r.id DESC LIMIT ? OFFSET ?
                """;
        var rows = readPage(member, workflow, () -> db.query(sql, (rs, i) -> new OwnEntry(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant()),
                parameters));
        return new OwnPage(rows.stream().limit(pageSize).toList(), rows.size() > pageSize);
    }

    private static String seek(Position after, String comparison) {
        return after == null ? "" : " AND (submission.recorded_at, r.id) " + comparison + " (?, ?)\n";
    }

    private static Object[] pageParameters(Position after, int page, int size, Object... scope) {
        var parameters = new ArrayList<>(List.of(scope));
        if (after != null) {
            parameters.add(Timestamp.from(after.submittedAt()));
            parameters.add(after.id());
        }
        parameters.add(size + 1);
        parameters.add((page - 1L) * size);
        return parameters.toArray();
    }

    private <T> T readPage(Member member, boolean workflow, java.util.function.Supplier<T> query) {
        if (!workflow) return query.get();
        return transaction.execute(tx -> {
            connections.lockActive(member);
            return query.get();
        });
    }

    Dashboard dashboard(SottoIdentity actor, String org) {
        Member member = connections.requireMember(org, actor);
        var policy = eligibility(actor, org, member.activeAttempt());
        requireEligibility(policy.readHistory());
        boolean reviewerRole = member.scope().role().isAdminOrOwner();
        boolean canReview = reviewerRole && policy.review();
        boolean owner = member.scope().role() == ConnectionApi.Role.OWNER;
        return transaction.execute(tx -> {
            connections.lockActive(member);
            var own = outstanding(member, actor.userId(), OWN_REQUEST);
            if (!canReview) return new Dashboard(own, null, List.of(), reviewerRole, owner);

            var review = outstanding(member, actor.userId(), OTHER_REQUEST);
            var activity = db.query("""
                    SELECT r.id, r.label, h.state, h.recorded_at
                    """ + SCOPED_REQUESTS + """
                    LEFT JOIN environment_review_policies p ON (p.issuer, p.org_id, p.env_id, p.version)
                        = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                    JOIN request_history h ON h.request_id = r.id
                    WHERE
                    """ + ORGANISATION_SCOPE + " AND (r.requester_id = ? OR "
                    + ReviewerGroupRouting.visibleToReviewer("p.reviewer_group_id") + ")\n" + """
                    ORDER BY h.recorded_at DESC, h.id DESC LIMIT 8
                    """, (rs, i) -> new Activity(rs.getObject(1, UUID.class), rs.getString(2),
                            rs.getString(3), rs.getTimestamp(4).toInstant()),
                    member.issuer(), member.org(), member.activeAttempt(), actor.userId(), actor.userId());
            return new Dashboard(own, review, activity, false, owner);
        });
    }

    private static String reviewOrGrantRouting() {
        return "(r.state = 'Approved' OR " + ReviewerGroupRouting.visibleToReviewer("p.reviewer_group_id") + ")";
    }

    private Outstanding outstanding(Member member, String user, String relationship) {
        boolean reviewing = relationship.equals(OTHER_REQUEST);
        String routing = reviewing ? " AND " + reviewOrGrantRouting() : "";
        Object[] parameters = reviewing
                ? new Object[]{member.issuer(), member.org(), member.activeAttempt(), user, user}
                : new Object[]{member.issuer(), member.org(), member.activeAttempt(), user};
        return db.queryForObject("""
                SELECT count(*) FILTER (WHERE r.state = 'Pending'), count(*) FILTER (WHERE r.state = 'Approved')
                """ + SCOPED_REQUESTS + """
                LEFT JOIN environment_review_policies p ON (p.issuer, p.org_id, p.env_id, p.version)
                    = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                WHERE
                """ + ORGANISATION_SCOPE + " AND " + relationship + routing
                + " AND " + OPEN_REQUEST + " AND " + UNEXPIRED_APPROVAL + """
                AND EXISTS (SELECT 1 FROM request_history WHERE request_id = r.id)
                """, (rs, i) -> new Outstanding(rs.getLong(1), rs.getLong(2)),
                parameters);
    }

    private Viewer viewer(SottoIdentity actor, Reference ref, boolean mine) {
        if (mine && ref.state().equals("Pending")) {
            try {
                var check = connections.readiness(ref.org(), actor, ref.env());
                if (check.facts().isPresent() && !check.facts().get().member()) throw new Missing();
                // For an absent environment the adapter checks membership separately.
                return new Viewer(check.activeAttempt(), check.facts().map(f -> !f.reviewerAvailable()).orElse(false));
            } catch (AccessDeniedException denied) {
                throw new Missing();
            } catch (OrganisationConnections.MetadataUnavailable unavailable) {
                // Guidance may be unavailable while a fresh role check can still authorise history and withdrawal.
            }
        }
        Member member = memberForRequest(actor, ref.org());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new Missing();
        return new Viewer(member.activeAttempt(), false);
    }

    Detail detail(SottoIdentity actor, UUID id) {
        var ref = reference(actor, id);
        boolean mine = ref.requester().equals(actor.userId());
        Viewer viewer = viewer(actor, ref, mine);
        var policy = eligibility(actor, ref.org(), viewer.activeAttempt());
        requireEligibility(policy.readHistory());
        URI organisation = URI.create(actor.issuer()).resolve("/app/orgs/" + ref.org() + "/");
        boolean temporaryAvailable = ref.requestedEnd() != null && !mine && policy.review() && ref.state().equals("Pending")
                && temporarySupported(ref.org(), viewer.activeAttempt(), ref.env(), ref.requester());
        return transaction.execute(tx -> {
            Request request = db.query("""
                    SELECT r.label, r.requester_id, r.reason, r.state, p.version, p.review_instructions, p.reviewer_threshold, p.reviewer_group_id
                    FROM access_requests r
                    LEFT JOIN environment_review_policies p ON (p.issuer, p.org_id, p.env_id, p.version)
                        = (r.issuer, r.org_id, r.env_id, r.review_policy_version)
                    JOIN available_organisation_connections c ON (c.issuer, c.org_id) = (r.issuer, r.org_id)
                    WHERE r.issuer = ? AND r.org_id = ? AND r.id = ? AND r.requester_id = ?
                    AND c.active_attempt = ? FOR SHARE OF r, c
                    """, rs -> rs.next() ? new Request(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), RequestReviewPolicy.readWithGroup(rs, 5)) : null,
                    actor.issuer(), ref.org(), id, ref.requester(), viewer.activeAttempt());
            if (request == null) throw new Missing();
            if (!mine && !request.state().equals("Approved")) {
                var groupMembers = ReviewerGroupRouting.members(db, actor.issuer(), ref.org(),
                        request.reviewPolicy().reviewerGroupId(), false);
                if (groupMembers != null && !groupMembers.contains(actor.userId())) throw new Missing();
            }
            var history = db.query("""
                    SELECT state, actor_id, recorded_at, closure_reason, decline_note
                    FROM request_history WHERE request_id = ? ORDER BY id
                    """, (rs, i) -> new Event(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(),
                    rs.getString(4), rs.getString(5)), id);
            Temporary temporary = ref.requestedEnd() == null ? null : db.query("""
                    SELECT h.approved_end_at, r.observed_deadline_status, r.recorded_end_at
                    FROM access_requests r LEFT JOIN request_history h
                      ON h.request_id = r.id AND h.state = 'Approved'
                    WHERE r.id = ?
                    """, rs -> {
                if (!rs.next()) return null;
                Instant approved = instant(rs.getTimestamp(1));
                String status = rs.getString(2);
                if (status == null && approved != null) status = "awaiting_grant";
                if (status == null && request.state().equals("Access already granted")) status = "granted_without_approval";
                return new Temporary(ref.requestedEnd(), approved, status, instant(rs.getTimestamp(3)));
            }, id);
            boolean approvalElapsed = request.state().equals("Approved") && temporary != null && temporary.approvedEnd() != null
                    && !temporary.approvedEnd().isAfter(databaseNow().toInstant());
            int required = request.reviewPolicy().reviewerThreshold();
            var progress = required > 1
                    ? new ReviewProgress(required, votes(id), request.reviewPolicy().reviewerGroupId() != null) : null;
            return new Detail(request, history, mine, viewer.needsReviewer() && request.state().equals("Pending"),
                    organisation.resolve("environments/" + ref.env()), organisation.resolve("members"), policy, ref.org(),
                    ref.env(), temporary, temporaryAvailable, approvalElapsed, progress);
        });
    }
}
