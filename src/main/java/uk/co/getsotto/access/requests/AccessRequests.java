package uk.co.getsotto.access.requests;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class AccessRequests {
    private static final Eligibility SELF_HOSTED = new Eligibility(true, true, true, true);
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
                URI environmentUrl, URI membersUrl, String problem, boolean submissionAllowed) {
        public boolean canSubmit() { return submissionAllowed && open == null && !grantPresent && reviewerAvailable; }
    }
    record Request(String label, String requester, String reason, String state) {}
    record Event(String state, String actor, Instant at, String closureReason) {}
    record Detail(Request request, List<Event> history, boolean mine, boolean needsReviewer, URI environmentUrl,
                  URI membersUrl, Eligibility eligibility, String org, String environment) {
        public boolean canReview() { return !mine && eligibility.review() && request.state().equals("Pending"); }
        public boolean canWithdraw() { return mine && eligibility.withdrawOwn() && Action.WITHDRAW.accepts(request.state()); }
        public boolean canReviewNext() {
            return !mine && eligibility.review() && history.stream().anyMatch(event ->
                    event.state().equals(Action.APPROVE.outcome) || event.state().equals(Action.DECLINE.outcome));
        }
    }
    record QueueEntry(UUID id, String label, String requester, Instant submittedAt) {}
    record QueuePage(List<QueueEntry> entries, boolean hasNext, boolean reviewAllowed) {}
    private record Viewer(UUID activeAttempt, boolean needsReviewer) {}
    private record Reference(String org, String env, String requester, String state) {}

    enum Action {
        APPROVE("Approved"), DECLINE("Declined"), WITHDRAW("Withdrawn");

        final String outcome;
        Action(String outcome) { this.outcome = outcome; }

        boolean accepts(String state) {
            return state.equals("Pending") || (this == WITHDRAW && state.equals("Approved"));
        }
    }
    static final class Missing extends RuntimeException {}
    static final class EligibilityDenied extends RuntimeException {}

    private Eligibility eligibility(SottoIdentity actor, String org, UUID attempt) {
        return connections.cloudPolicyEnabled() ? connections.eligibility(org, actor, attempt) : SELF_HOSTED;
    }

    private static void requireEligibility(boolean allowed) {
        if (!allowed) throw new EligibilityDenied();
    }

    Page inspect(SottoIdentity actor, String org, String env) {
        return intake(actor, org, env, false, null);
    }

    Page submit(SottoIdentity actor, String org, String env, String reason) {
        return intake(actor, org, env, true, reason);
    }

    private Page intake(SottoIdentity actor, String org, String env, boolean submit, String reason) {
        if (!ConnectionApi.identifier(env)) throw new Missing();
        var check = connections.readiness(org, actor, env);
        var facts = check.facts().orElseThrow(Missing::new);
        var target = new Target(actor.issuer(), org, env, actor.userId());
        if (!facts.member()) throw new AccessDeniedException("Current membership required");
        var policy = eligibility(actor, org, check.activeAttempt());
        requireEligibility(policy.readHistory() && (!submit || policy.submit()));
        URI organisation = URI.create(actor.issuer()).resolve("/app/orgs/" + org + "/");

        // Finish the network checks before locking either the publication or the connection.
        return transaction.execute(tx -> {
            String label = db.query("""
                    SELECT p.label FROM environment_publications p JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE p.issuer = ? AND p.org_id = ? AND p.env_id = ? AND p.published AND c.active_attempt = ?
                    FOR SHARE OF p, c
                    """, rs -> rs.next() ? rs.getString(1) : null, actor.issuer(), org, env, check.activeAttempt());
            if (label == null) throw new Missing();
            Open open = open(target);
            String problem = null;
            if (submit && open == null && !facts.grantPresent() && facts.reviewerAvailable()) {
                if (validReason(reason)) {
                    // A concurrent winner may already have closed by the time we can see it.
                    do {
                        open = insert(target, label, reason);
                    } while (open == null);
                } else {
                    problem = "Use up to 500 characters of plain text for the reason.";
                }
            }
            return new Page(label, open, facts.grantPresent(), facts.reviewerAvailable(),
                    organisation.resolve("environments/" + env), organisation.resolve("members"), problem, policy.submit());
        });
    }

    private static boolean validReason(String reason) {
        return reason == null || (reason.codePointCount(0, reason.length()) <= 500 && reason.codePoints().noneMatch(
                c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'));
    }

    private Open open(Target target) {
        return db.query("""
                SELECT id, state FROM access_requests WHERE issuer = ? AND org_id = ? AND env_id = ?
                AND requester_id = ? AND state IN ('Pending', 'Approved') FOR SHARE
                """, rs -> rs.next() ? new Open(rs.getObject(1, UUID.class), rs.getString(2)) : null,
                target.issuer(), target.org(), target.env(), target.requester());
    }

    private Open insert(Target target, String label, String reason) {
        UUID id = UUID.randomUUID();
        int added = db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, reason, state)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'Pending') ON CONFLICT (issuer, org_id, env_id, requester_id)
                WHERE state IN ('Pending', 'Approved') DO NOTHING
                """, id, target.issuer(), target.org(), target.env(), target.requester(), label, reason == null || reason.isBlank() ? null : reason.strip());
        if (added == 0) {
            // A new statement sees the concurrent winner after its transaction commits.
            return open(target);
        }
        db.update("INSERT INTO request_history (request_id, state, actor_id) VALUES (?, 'Pending', ?)", id, target.requester());
        return new Open(id, "Pending");
    }

    private Reference reference(SottoIdentity actor, UUID id) {
        var ref = db.query("""
                SELECT org_id, env_id, requester_id, state FROM access_requests JOIN available_organisation_connections USING (issuer, org_id)
                WHERE issuer = ? AND id = ?
                """,
                rs -> rs.next() ? new Reference(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) : null,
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

    boolean act(SottoIdentity actor, UUID id, Action action) {
        var ref = reference(actor, id);
        Member member = memberForRequest(actor, ref.org());
        boolean mine = ref.requester().equals(actor.userId());
        if (!mine && !member.scope().role().isAdminOrOwner()) throw new Missing();
        if (mine != (action == Action.WITHDRAW)) throw new AccessDeniedException("Action unavailable to this person");
        var policy = eligibility(actor, ref.org(), member.activeAttempt());
        requireEligibility(action == Action.WITHDRAW ? policy.withdrawOwn() : policy.review());

        return transaction.execute(tx -> {
            // Reconnects invalidate the role check. Competing decisions must see the winning request state.
            String state = db.query("""
                    SELECT r.state FROM access_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE r.id = ? AND r.issuer = ? AND r.org_id = ? AND r.requester_id = ? AND c.active_attempt = ?
                    FOR SHARE OF c FOR UPDATE OF r
                    """, rs -> rs.next() ? rs.getString(1) : null, id, member.issuer(), member.org(), ref.requester(), member.activeAttempt());
            if (state == null) throw new Missing();
            if (!action.accepts(state)) return false;
            db.update("UPDATE access_requests SET state = ? WHERE id = ?", action.outcome, id);
            db.update("""
                    INSERT INTO request_history (request_id, state, actor_id, recorded_at)
                    VALUES (?, ?, ?, clock_timestamp())
                    """, id, action.outcome, actor.userId());
            return true;
        });
    }

    QueuePage queue(SottoIdentity actor, String org, int page) {
        return queue(actor, org, page, "Pending");
    }

    QueuePage awaitingGrant(SottoIdentity actor, String org, int page) {
        return queue(actor, org, page, Action.APPROVE.outcome);
    }

    private QueuePage queue(SottoIdentity actor, String org, int page, String state) {
        Member member = connections.requireMember(org, actor);
        if (!member.scope().role().isAdminOrOwner()) throw new AccessDeniedException("Reviewer role required");
        var policy = eligibility(actor, org, member.activeAttempt());
        requireEligibility(policy.readHistory());
        final int pageSize = 12;
        var rows = db.query("""
                SELECT r.id, r.label, r.requester_id, submission.recorded_at FROM access_requests r
                JOIN available_organisation_connections c USING (issuer, org_id)
                JOIN LATERAL (SELECT recorded_at FROM request_history WHERE request_id = r.id ORDER BY id LIMIT 1) submission ON true
                WHERE r.issuer = ? AND r.org_id = ? AND c.active_attempt = ? AND r.state = ? AND r.requester_id <> ?
                ORDER BY submission.recorded_at, r.id LIMIT ? OFFSET ?
                """, (rs, i) -> new QueueEntry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()),
                member.issuer(), member.org(), member.activeAttempt(), state, actor.userId(), pageSize + 1, (page - 1L) * pageSize);
        return new QueuePage(rows.stream().limit(pageSize).toList(), rows.size() > pageSize, policy.review());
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
        return transaction.execute(tx -> {
            Request request = db.query("""
                    SELECT r.label, r.requester_id, r.reason, r.state FROM access_requests r
                    JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE r.issuer = ? AND r.org_id = ? AND r.id = ? AND r.requester_id = ?
                    AND c.active_attempt = ? FOR SHARE OF r, c
                    """, rs -> rs.next() ? new Request(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) : null,
                    actor.issuer(), ref.org(), id, ref.requester(), viewer.activeAttempt());
            if (request == null) throw new Missing();
            var history = db.query("SELECT state, actor_id, recorded_at, closure_reason FROM request_history WHERE request_id = ? ORDER BY id",
                    (rs, i) -> new Event(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getString(4)), id);
            return new Detail(request, history, mine, viewer.needsReviewer() && request.state().equals("Pending"),
                    organisation.resolve("environments/" + ref.env()), organisation.resolve("members"), policy, ref.org(), ref.env());
        });
    }
}
