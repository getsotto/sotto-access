package uk.co.getsotto.access.requests;

import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.assertj.core.groups.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.environments.CatalogueViewFixture;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnectionFixture;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;
import uk.co.getsotto.access.sotto.WorkflowDelegation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static uk.co.getsotto.access.requests.AccessRequests.Action.*;
import static uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus.*;

class AccessRequestsPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static DriverManagerDataSource source;
    private static JdbcTemplate db;
    private final OrganisationConnections connections = mock(OrganisationConnections.class);
    private final SottoIdentity actor = new SottoIdentity("https://" + UUID.randomUUID() + ".test/integrations/access/oidc", "alice");
    private final String org = UUID.randomUUID().toString();
    private final UUID attempt = UUID.randomUUID();
    private AccessRequests requests;
    private EnvironmentUnpublication publication;
    private TransactionTemplate tx;

    @BeforeAll
    static void migrate() {
        PG.start();
        source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        source.setSchema("access");
        db = new JdbcTemplate(source);
    }

    @AfterAll
    static void stop() { PG.stop(); }

    @BeforeEach
    void publish() throws Exception {
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, ?, ?, ?, 'test', decode('00','hex'))
                """, actor.issuer(), org, attempt, UUID.randomUUID());
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'env', 'Payments')",
                actor.issuer(), org);
        authorise(actor, ConnectionApi.Role.MEMBER);
        ready(true, false, true);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        requests = new AccessRequests(connections, db, tx);
        publication = new EnvironmentUnpublication(connections, db, tx);
    }

    private ConnectionApi.Membership authorise(SottoIdentity viewer, ConnectionApi.Role role) {
        var membership = mock(ConnectionApi.Membership.class);
        when(membership.role()).thenReturn(role);
        when(connections.requireMember(org, viewer)).thenReturn(new OrganisationConnections.Member(actor.issuer(), org, attempt, membership));
        return membership;
    }

    private ConnectionApi.Membership publicationManager(SottoIdentity viewer, ConnectionApi.Role role) throws Failure {
        var scope = authorise(viewer, role);
        when(scope.ownsEnvironment("env")).thenReturn(true);
        return scope;
    }

    private void ready(boolean member, boolean granted, boolean reviewer) throws Exception {
        when(connections.readiness(org, actor, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(attempt,
                Optional.of(new ConnectionApi.Readiness(member, granted, reviewer))));
    }

    private void reviewThreshold(long version, int required) {
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, reviewer_threshold, author_id)
                VALUES (?, ?, 'env', ?, ?, 'owner')
                """, actor.issuer(), org, version, required);
    }

    @Test
    void singleApprovalGroupUsesCurrentMembershipAndRequiresBrowser() throws Exception {
        UUID group = UUID.randomUUID();
        db.update("INSERT INTO reviewer_groups (issuer, org_id, group_id, label) VALUES (?, ?, ?, 'Payments')",
                actor.issuer(), org, group);
        db.update("INSERT INTO reviewer_group_members VALUES (?, ?, ?, 'first'), (?, ?, ?, 'second')",
                actor.issuer(), org, group, actor.issuer(), org, group);
        db.update("""
                INSERT INTO environment_review_policies
                    (issuer, org_id, env_id, version, reviewer_threshold, author_id, reviewer_group_id)
                VALUES (?, ?, 'env', 1, 1, 'owner', ?)
                """, actor.issuer(), org, group);
        var first = new SottoIdentity(actor.issuer(), "first");
        var second = new SottoIdentity(actor.issuer(), "second");
        authorise(first, ConnectionApi.Role.ADMIN);
        authorise(second, ConnectionApi.Role.OWNER);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 1, List.of("first", "second")))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        var now = Instant.now();
        var notifications = reminders(now.plus(Duration.ofDays(2)), true);
        notifications.setEnabled(first, org, true);
        notifications.setEnabled(second, org, true);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        assertThatThrownBy(() -> requests.workflowAct(first, id, UUID.randomUUID(), APPROVE, "Pending", null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        conflict -> assertThat(conflict.browserPath()).isEqualTo("/requests/" + id));
        db.update("DELETE FROM reviewer_group_members WHERE (issuer, org_id, group_id, user_id) = (?, ?, ?, 'first')",
                actor.issuer(), org, group);

        assertThat(notifications.inbox(first, org, 1).notices()).isEmpty();
        assertThat(notifications.inbox(second, org, 1).notices()).hasSize(1);
        assertThat(requests.workflowQueue(first, org, null, false).entries()).isEmpty();
        assertThat(requests.workflowQueue(second, org, null, false).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(id);
        assertThatThrownBy(() -> requests.detail(first, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> requests.act(first, id, APPROVE, null)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(requests.dashboard(first, org).review().pending()).isZero();
        assertThat(requests.dashboard(first, org).activity()).isEmpty();
        var dashboard = requests.dashboard(second, org);
        assertThat(dashboard.review().pending()).isEqualTo(1);
        assertThat(dashboard.activity()).extracting(AccessRequests.Activity::request).containsExactly(id);

        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 1, List.of("second")))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        assertThat(requests.act(second, id, APPROVE, null)).isTrue();
        assertThat(requests.detail(actor, id).request().state()).isEqualTo("Approved");
        assertThat(requests.detail(first, id).request().state()).isEqualTo("Approved");
        assertThat(requests.detail(first, id).canReview()).isFalse();
        assertThat(requests.awaitingGrant(first, org, 1).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(id);
        assertThat(requests.workflowQueue(first, org, null, true).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(id);
        assertThat(requests.dashboard(first, org).review().awaitingGrant()).isOne();
        db.update("UPDATE access_requests SET grant_absent_attempt = ?, next_check_at = ? WHERE id = ?",
                attempt, java.sql.Timestamp.from(now.plus(Duration.ofDays(3))), id);
        assertThat(notifications.inbox(first, org, 1).grantDigest().count()).isOne();

    }

    @Test
    void multipleApprovalsUsePinnedPolicyAndRecheckCurrentVoters() throws Exception {
        reviewThreshold(1, 2);
        var first = new SottoIdentity(actor.issuer(), "first");
        var second = new SottoIdentity(actor.issuer(), "second");
        authorise(first, ConnectionApi.Role.ADMIN);
        authorise(second, ConnectionApi.Role.OWNER);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 2, null))
                .thenReturn(ConnectionApi.ReviewerThreshold.TEMPORARILY_UNKNOWN, ConnectionApi.ReviewerThreshold.SUFFICIENT);
        assertThat(requests.submit(actor, org, "env", null).open()).isNull();
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", UUID.randomUUID(), null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        conflict -> assertThat(conflict.browserPath()).isEqualTo("/orgs/" + org + "/environments/env"));

        UUID id = requests.submit(actor, org, "env", null).open().id();
        reviewThreshold(2, 1);
        assertThatThrownBy(() -> requests.workflowAct(first, id, UUID.randomUUID(), APPROVE, "Pending", null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        conflict -> assertThat(conflict.browserPath()).isEqualTo("/requests/" + id));
        assertThat(requests.act(first, id, APPROVE, null)).isTrue();
        assertThat(requests.act(first, id, APPROVE, null)).isFalse();

        when(connections.reviewerThreshold(eq(org), eq(attempt), eq("env"), eq(actor.userId()), eq(2),
                argThat(ids -> ids != null && ids.size() == 2 && ids.containsAll(List.of("first", "second")))))
                .thenReturn(ConnectionApi.ReviewerThreshold.INSUFFICIENT, ConnectionApi.ReviewerThreshold.SUFFICIENT);
        assertThat(requests.act(second, id, APPROVE, null)).isTrue();
        var pending = requests.detail(actor, id);
        assertThat(pending.request().state()).isEqualTo("Pending");
        assertThat(pending.reviewProgress().required()).isEqualTo(2);
        assertThat(pending.reviewProgress().votes()).extracting(AccessRequests.Vote::reviewer)
                .containsExactlyInAnyOrder("first", "second");
        assertThat(requests.act(second, id, APPROVE, null)).isTrue();
        var approved = requests.detail(actor, id);
        assertThat(approved.reviewProgress().votes()).isEqualTo(pending.reviewProgress().votes());
        assertThat(approved.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved");
    }

    @Test
    void pendingQueueMarksOnlyTheRequestsTheReviewerHasApproved() throws Exception {
        reviewThreshold(1, 2);
        var first = new SottoIdentity(actor.issuer(), "first");
        var second = new SottoIdentity(actor.issuer(), "second");
        var other = new SottoIdentity(actor.issuer(), "bob");
        authorise(first, ConnectionApi.Role.ADMIN);
        authorise(second, ConnectionApi.Role.OWNER);
        authorise(other, ConnectionApi.Role.MEMBER);
        when(connections.readiness(org, other, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(attempt,
                Optional.of(new ConnectionApi.Readiness(true, false, true))));
        for (var requester : List.of(actor, other)) {
            when(connections.reviewerThreshold(org, attempt, "env", requester.userId(), 2, null))
                    .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        }
        UUID id = requests.submit(actor, org, "env", null).open().id();
        UUID otherId = requests.submit(other, org, "env", null).open().id();

        assertThat(requests.act(first, id, APPROVE, null)).isTrue();
        assertThat(queueApprovals(first)).containsExactly(tuple(id, 1L, true), tuple(otherId, 0L, false));
        assertThat(queueApprovals(second)).containsExactly(tuple(id, 1L, false), tuple(otherId, 0L, false));

        when(connections.reviewerThreshold(eq(org), eq(attempt), eq("env"), eq(actor.userId()), eq(2),
                argThat(ids -> ids != null && ids.size() == 2)))
                .thenReturn(ConnectionApi.ReviewerThreshold.INSUFFICIENT);
        assertThat(requests.act(second, id, APPROVE, null)).isTrue();
        assertThat(queueApprovals(first)).containsExactly(tuple(id, 2L, true), tuple(otherId, 0L, false));
        assertThat(queueApprovals(second)).containsExactly(tuple(id, 2L, true), tuple(otherId, 0L, false));
    }

    private List<Tuple> queueApprovals(SottoIdentity reviewer) {
        return requests.queue(reviewer, org, 1).entries().stream()
                .map(entry -> tuple(entry.id(), entry.approvalCount(), entry.ownApprovalRecorded())).toList();
    }

    @Test
    void temporaryVotesForDifferentEndsRemainPendingAndOneDeclineClosesTheRequest() throws Exception {
        reviewThreshold(1, 2);
        var first = new SottoIdentity(actor.issuer(), "first");
        var second = new SottoIdentity(actor.issuer(), "second");
        authorise(first, ConnectionApi.Role.ADMIN);
        authorise(second, ConnectionApi.Role.ADMIN);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 2, null))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        when(connections.temporarySupported(org, attempt, "env", actor.userId())).thenReturn(true);
        var end = Instant.parse("2099-12-01T10:00:00Z");
        var later = end.plus(Duration.ofHours(1));
        UUID id = requests.submit(actor, org, "env", null, end).open().id();

        assertThat(requests.act(first, id, APPROVE, null, end)).isTrue();
        assertThat(requests.act(second, id, APPROVE, null, later)).isTrue();
        assertThat(requests.act(second, id, APPROVE, null, end)).isFalse();
        var pending = requests.detail(actor, id);
        assertThat(pending.request().state()).isEqualTo("Pending");
        assertThat(pending.reviewProgress().deadlineGuidance()).contains("withdraw and submit again");

        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 1, List.of(first.userId())))
                .thenReturn(ConnectionApi.ReviewerThreshold.TEMPORARILY_UNKNOWN, ConnectionApi.ReviewerThreshold.SUFFICIENT);
        assertThatThrownBy(() -> requests.act(first, id, DECLINE, null))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(requests.act(first, id, DECLINE, "Declined after further review")).isTrue();
        var declined = requests.detail(actor, id);
        assertThat(declined.request().state()).isEqualTo("Declined");
        assertThat(declined.reviewProgress().votes()).extracting(AccessRequests.Vote::approvedEnd)
                .containsExactlyInAnyOrder(end, later);
    }

    @Test
    void temporaryQuorumUsesTheAgreedEndAtPostgresPrecision() throws Exception {
        reviewThreshold(1, 2);
        var first = new SottoIdentity(actor.issuer(), "first");
        var second = new SottoIdentity(actor.issuer(), "second");
        authorise(first, ConnectionApi.Role.ADMIN);
        authorise(second, ConnectionApi.Role.ADMIN);
        when(connections.temporarySupported(org, attempt, "env", actor.userId())).thenReturn(true);
        when(connections.reviewerThreshold(eq(org), eq(attempt), eq("env"), eq(actor.userId()), eq(2),
                any()))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        var end = Instant.parse("2099-12-01T10:00:00.123456Z");
        UUID id = requests.submit(actor, org, "env", null, end).open().id();

        assertThat(requests.act(first, id, APPROVE, null, end.plusNanos(100))).isTrue();
        assertThat(requests.act(second, id, APPROVE, null, end.plusNanos(900))).isTrue();
        var approved = requests.detail(actor, id);
        assertThat(approved.request().state()).isEqualTo("Approved");
        assertThat(approved.temporary().approvedEnd()).isEqualTo(end);
        assertThat(approved.reviewProgress().votes()).extracting(AccessRequests.Vote::approvedEnd).containsOnly(end);
    }

    @Test
    void pendingRequestsCapDistinctVotesAtTheCandidateLimit() throws Exception {
        reviewThreshold(1, 2);
        var reviewer = new SottoIdentity(actor.issuer(), "extra");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 2, null))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        db.update("""
                INSERT INTO access_reviewer_votes (request_id, reviewer_id, approved_at)
                SELECT ?, 'reviewer-' || n, clock_timestamp() FROM generate_series(1, 50) n
                """, id);

        assertThat(requests.act(reviewer, id, APPROVE, null)).isFalse();
        var pending = requests.detail(actor, id);
        assertThat(pending.reviewProgress().votes()).hasSize(50);
        assertThat(pending.reviewProgress().limitGuidance()).contains("withdraw and submit again");
    }

    @Test
    void replacementGroupReviewerCanVoteAfterFiftyDepartedVoters() throws Exception {
        UUID group = UUID.randomUUID();
        db.update("INSERT INTO reviewer_groups (issuer, org_id, group_id, label) VALUES (?, ?, ?, 'Payments')",
                actor.issuer(), org, group);
        db.update("INSERT INTO reviewer_group_members VALUES (?, ?, ?, 'first'), (?, ?, ?, 'second')",
                actor.issuer(), org, group, actor.issuer(), org, group);
        db.update("""
                INSERT INTO environment_review_policies
                    (issuer, org_id, env_id, version, reviewer_threshold, author_id, reviewer_group_id)
                VALUES (?, ?, 'env', 1, 2, 'owner', ?)
                """, actor.issuer(), org, group);
        var first = new SottoIdentity(actor.issuer(), "first");
        authorise(first, ConnectionApi.Role.ADMIN);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 2, List.of("first", "second")))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        when(connections.reviewerThreshold(org, attempt, "env", actor.userId(), 1, List.of("first")))
                .thenReturn(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        db.update("""
                INSERT INTO access_reviewer_votes (request_id, reviewer_id, approved_at)
                SELECT ?, 'departed-' || n, clock_timestamp() FROM generate_series(1, 50) n
                """, id);

        assertThat(requests.act(first, id, APPROVE, null)).isTrue();
        var pending = requests.detail(actor, id);
        assertThat(pending.request().state()).isEqualTo("Pending");
        assertThat(pending.reviewProgress().votes()).hasSize(51);
        assertThat(pending.reviewProgress().limitGuidance()).isNull();
    }

    @Test
    void temporaryApprovalPreservesTheProposalAndRejectsElapsedOrUnreviewedDecisions() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        var proposed = Instant.parse("2099-12-01T10:00:00Z");
        var approved = proposed.minus(Duration.ofHours(1));
        assertThat(requests.submit(actor, org, "env", "handover", proposed).problem()).contains("unavailable");
        when(connections.temporarySupported(org, attempt, "env", actor.userId())).thenReturn(true);
        assertThat(requests.inspect(actor, org, "env").temporaryAvailable()).isTrue();
        assertThat(requests.submit(actor, org, "env", "handover", Instant.EPOCH).open()).isNull();

        var id = requests.submit(actor, org, "env", "handover", proposed).open().id();
        assertThat(requests.detail(reviewer, id).temporary().requestedEnd()).isEqualTo(proposed);
        String token = "a".repeat(43);
        var delegation = mock(WorkflowDelegation.class);
        when(delegation.authenticateForAction(token)).thenReturn(reviewer);
        var mvc = MockMvcBuilders.standaloneSetup(new WorkflowActionController(delegation, requests)).build();
        var key = UUID.randomUUID();
        String actionPath = "/api/workflow/v1/requests/" + id + "/actions";
        mvc.perform(post(actionPath).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action":"approve","expectedState":"Pending"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.currentState").value("Pending"))
                .andExpect(jsonPath("$.browserPath").value("/requests/" + id));
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_action_retries WHERE retry_key = ?", Long.class, key))
                .isZero();
        mvc.perform(post(actionPath).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action":"approve","expectedState":"Approved"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.browserPath").doesNotHaveJsonPath());
        when(delegation.authenticateForAction(token)).thenReturn(actor);
        mvc.perform(post(actionPath).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"action":"approve","expectedState":"Pending"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.browserPath").doesNotHaveJsonPath());
        assertThatThrownBy(() -> requests.act(reviewer, id, APPROVE, null, Instant.EPOCH))
                .isInstanceOf(AccessRequests.InvalidTemporaryEnd.class);
        assertThat(requests.detail(reviewer, id).history()).extracting(AccessRequests.Event::state).containsExactly("Pending");

        assertThat(requests.act(reviewer, id, APPROVE, null, approved)).isTrue();
        var detail = requests.detail(actor, id);
        assertThat(detail.temporary()).isEqualTo(new AccessRequests.Temporary(proposed, approved, "awaiting_grant", null));
        assertThat(detail.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved");
    }

    @Test
    void grantDigestCoalescesOverdueApprovalsAndRequiresFreshEvidenceAndReviewAccess() throws Exception {
        Instant threshold = Instant.parse("2090-02-02T00:00:00Z");
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var role = authorise(reviewer, ConnectionApi.Role.ADMIN);
        var before = reminders(threshold.minusSeconds(1), true);
        var at = reminders(threshold, true);
        var next = reminders(threshold.plusSeconds(60), true);
        before.setEnabled(reviewer, org, true);
        before.setEnabled(actor, org, true);
        UUID first = datedRequest("Approved", threshold.minus(Duration.ofHours(24)));
        UUID second = datedRequest("Approved", threshold.minus(Duration.ofHours(24)));
        UUID pending = datedRequest("Pending", threshold.minus(Duration.ofHours(48)));
        var absent = new GrantCheck(attempt, ABSENT);
        when(connections.checkGrant(eq(org), eq("env"), anyString())).thenReturn(absent);
        assertThat(at.inbox(reviewer, org, 1).grantDigest()).isNull();
        worker(threshold.minusSeconds(1)).checkDue();

        assertThat(before.inbox(reviewer, org, 1).grantDigest()).isNull();
        var digest = new RequestNotifications.GrantDigest(java.time.LocalDate.of(2090, 2, 2), 2);
        assertThat(at.inbox(reviewer, org, 1).grantDigest()).isEqualTo(digest);
        assertThat(at.inbox(reviewer, org, 1).grantDigest()).isEqualTo(digest);
        assertThat(at.inbox(reviewer, org, 2).grantDigest()).isNull();
        assertThat(at.inbox(actor, org, 1).grantDigest()).isNull();
        assertThat(reminders(threshold, false).inbox(reviewer, org, 1).grantDigest()).isNull();
        assertThat(next.inbox(reviewer, org, 1).grantDigest()).isNull();

        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThat(at.inbox(reviewer, org, 1).grantDigest()).isNull();
        when(role.role()).thenReturn(ConnectionApi.Role.ADMIN);
        when(connections.cloudPolicyEnabled()).thenReturn(true);
        when(connections.eligibility(org, reviewer, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, true, true));
        assertThat(at.inbox(reviewer, org, 1).grantDigest()).isNull();
        when(connections.eligibility(org, reviewer, attempt))
                .thenReturn(new ConnectionApi.Eligibility(true, true, true, true));

        when(connections.checkGrant(org, "env", first.toString())).thenReturn(new GrantCheck(attempt, GRANTED));
        when(connections.checkGrant(org, "env", second.toString()))
                .thenThrow(new OrganisationConnections.MetadataUnavailable());
        worker(threshold.plusSeconds(60)).checkDue();
        assertThat(next.inbox(reviewer, org, 1).grantDigest()).isNull();
        assertThat(db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, first))
                .isEqualTo("Fulfilled");
        assertThat(db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, pending))
                .isEqualTo("Pending");
        doReturn(absent).when(connections).checkGrant(org, "env", second.toString());
        worker(threshold.plusSeconds(120)).checkDue();
        var refreshed = reminders(threshold.plusSeconds(120), true);
        assertThat(refreshed.inbox(reviewer, org, 1).grantDigest().count()).isOne();
        refreshed.setEnabled(reviewer, org, false);
        assertThat(refreshed.inbox(reviewer, org, 1).grantDigest()).isNull();
    }

    @Test
    void elapsedTemporaryApprovalIsRemovedFromGrantWorkAndReminders() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var notifications = reminders(now, true);
        notifications.setEnabled(reviewer, org, true);
        var expired = UUID.randomUUID();
        var approvedAt = java.sql.Timestamp.from(now.minus(Duration.ofDays(2)));
        var end = java.sql.Timestamp.from(now.minus(Duration.ofHours(1)));
        var permanent = datedRequest("Approved", approvedAt.toInstant());
        db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, state, requested_end_at)
                VALUES (?, ?, ?, 'env', ?, 'Temporary', 'Approved', ?)
                """, expired, actor.issuer(), org, actor.userId(), end);
        db.update("""
                INSERT INTO request_history (request_id, state, actor_id, recorded_at, approved_end_at)
                VALUES (?, 'Pending', ?, ?, NULL), (?, 'Approved', ?, ?, ?)
                """, expired, actor.userId(), approvedAt, expired, reviewer.userId(), approvedAt, end);
        db.update("UPDATE access_requests SET grant_absent_attempt = ?, next_check_at = ? WHERE id IN (?, ?)",
                attempt, java.sql.Timestamp.from(now.plusSeconds(60)), permanent, expired);

        assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(permanent);
        assertThat(requests.workflowQueue(reviewer, org, null, true).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(permanent);
        assertThat(requests.dashboard(reviewer, org).review().awaitingGrant()).isOne();
        assertThat(notifications.inbox(reviewer, org, 1).grantDigest().count()).isOne();
        assertThat(requests.detail(actor, expired).approvalElapsed()).isTrue();
        assertThat(requests.detail(actor, expired).temporary().approvedEnd()).isEqualTo(end.toInstant());
    }

    @Test
    void unpublicationClosesRenewalsBeforeTheEnvironmentCanBeRepublished() throws Exception {
        var manager = new SottoIdentity(actor.issuer(), "manager");
        publicationManager(manager, ConnectionApi.Role.ADMIN);
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO access_renewal_requests (id, issuer, org_id, env_id, requester_id,
                    grant_generation, deadline_revision, grant_end_at, requested_end_at, state)
                VALUES (?, ?, ?, 'env', 'member', 10, 0, '2099-01-01', '2099-01-02', 'Approved')
                """, id, actor.issuer(), org);
        var preview = publication.preview(manager, org, "env");
        assertThat(preview.approved()).isOne();
        publication.confirm(manager, org, "env", preview.version());
        db.update("UPDATE environment_publications SET published=true WHERE issuer=? AND org_id=? AND env_id='env'",
                actor.issuer(), org);
        assertThat(db.queryForObject("SELECT state FROM access_renewal_requests WHERE id = ?", String.class, id))
                .isEqualTo("Closed");
        assertThat(db.queryForObject("SELECT actor_id FROM renewal_history WHERE renewal_id = ? AND state = 'Closed'",
                String.class, id)).isEqualTo(manager.userId());
    }

    private RequestNotifications reminders(Instant now, boolean enabled) {
        return new RequestNotifications(connections, db, tx, Clock.fixed(now, ZoneOffset.UTC), enabled, Duration.ofHours(24));
    }

    @Test
    void reviewerStillSeesOrdinaryNoticesWhenTheDigestQueryFails() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        var notifications = reminders(Instant.now(), true);
        notifications.setEnabled(reviewer, org, true);
        UUID id = requests.submit(actor, org, "env", null).open().id();

        db.execute("ALTER TABLE access_requests RENAME COLUMN grant_absent_attempt TO unavailable");
        try {
            var inbox = notifications.inbox(reviewer, org, 1);
            assertThat(inbox.enabled()).isTrue();
            assertThat(inbox.grantDigest()).isNull();
            assertThat(inbox.notices()).extracting(RequestNotifications.Notice::request).containsExactly(id);
        } finally {
            db.execute("ALTER TABLE access_requests RENAME COLUMN unavailable TO grant_absent_attempt");
        }
    }

    @Test
    void reviewerSeesRequestCreatedAfterOptInEvenIfSubmissionTransactionStartedEarlier() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        var inbox = new RequestNotifications(connections, db, tx, Clock.systemUTC(), true, Duration.ofHours(24));
        var independent = new TransactionTemplate(tx.getTransactionManager());
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        UUID id = tx.execute(status -> {
            db.queryForObject("SELECT current_timestamp", java.sql.Timestamp.class);
            independent.executeWithoutResult(optIn -> inbox.setEnabled(reviewer, org, true));
            return requests.submit(actor, org, "env", null).open().id();
        });
        assertThat(inbox.inbox(reviewer, org, 1).notices()).extracting(RequestNotifications.Notice::request)
                .containsExactly(id);
    }

    @Test
    void notificationsUseOnlyCommittedEventsAndCurrentRecipientPermissions() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var role = authorise(reviewer, ConnectionApi.Role.ADMIN);
        var inbox = new RequestNotifications(connections, db, tx, Clock.systemUTC(), true, Duration.ofHours(24));
        assertThat(inbox.inbox(reviewer, org, 1).enabled()).isFalse();
        inbox.setEnabled(reviewer, org, true);
        inbox.setEnabled(actor, org, true);
        tx.executeWithoutResult(status -> {
            requests.submit(actor, org, "env", "rolled back");
            status.setRollbackOnly();
        });
        assertThat(inbox.inbox(reviewer, org, 1).notices()).isEmpty();

        UUID id = requests.submit(actor, org, "env", "private reason").open().id();
        assertThat(requests.submit(actor, org, "env", "retry").open().id()).isEqualTo(id);
        inbox.setEnabled(reviewer, org, true);
        assertThat(inbox.inbox(reviewer, org, 1).notices()).extracting(RequestNotifications.Notice::request)
                .containsExactly(id);
        assertThat(inbox.inbox(actor, org, 1).notices()).isEmpty();
        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThat(inbox.inbox(reviewer, org, 1).notices()).isEmpty();
        when(role.role()).thenReturn(ConnectionApi.Role.ADMIN);
        requests.act(reviewer, id, APPROVE, null);
        assertThat(inbox.inbox(reviewer, org, 1).notices()).isEmpty();
        assertThat(inbox.inbox(actor, org, 1).notices()).extracting(RequestNotifications.Notice::state)
                .containsExactly("Approved");

        when(connections.cloudPolicyEnabled()).thenReturn(true);
        var export = new ConnectionApi.Eligibility(false, false, true, true);
        when(connections.eligibility(org, actor, attempt)).thenReturn(export);
        assertThat(inbox.inbox(actor, org, 1).notices()).hasSize(1);
        when(connections.eligibility(org, actor, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, false, false));
        assertThatThrownBy(() -> inbox.inbox(actor, org, 1)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        inbox.setEnabled(actor, org, false);
        when(connections.eligibility(org, actor, attempt)).thenReturn(export);
        assertThat(inbox.inbox(actor, org, 1).enabled()).isFalse();
        assertThat(inbox.inbox(actor, org, 1).notices()).isEmpty();
        inbox.setEnabled(actor, org, true);
        assertThat(inbox.inbox(actor, org, 1).notices()).isEmpty();
        when(connections.requireMember(org, actor)).thenThrow(new AccessDeniedException("membership ended"));
        assertThatThrownBy(() -> inbox.inbox(actor, org, 1)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void ownRequestsRespectActorOrganisationConnectionAndCloudHistoryPolicy() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID own = requests.submit(actor, org, "env", "private reason").open().id();
        String otherOrg = UUID.randomUUID().toString();
        UUID otherAttempt = UUID.randomUUID();
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, ?, ?, ?, 'test', decode('00','hex'))
                """, actor.issuer(), otherOrg, otherAttempt, UUID.randomUUID());
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'env', 'Payments')",
                actor.issuer(), otherOrg);
        var otherMember = new OrganisationConnections.Member(actor.issuer(), otherOrg, otherAttempt, authorise(actor, ConnectionApi.Role.MEMBER));
        when(connections.requireMember(otherOrg, actor)).thenReturn(otherMember);
        when(connections.readiness(otherOrg, actor, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(otherAttempt,
                Optional.of(new ConnectionApi.Readiness(true, false, true))));
        UUID other = requests.submit(actor, otherOrg, "env", "other organisation").open().id();
        assertThat(requests.ownRequests(actor, otherOrg, 1, false).entries())
                .extracting(AccessRequests.OwnEntry::id).containsExactly(other);

        assertThat(requests.ownRequests(reviewer, org, 1, false).entries()).isEmpty();
        assertThat(requests.ownRequests(actor, org, 1, false).entries())
                .extracting(AccessRequests.OwnEntry::id).containsExactly(own);
        requests.act(reviewer, own, DECLINE, null);
        assertThat(requests.ownRequests(actor, org, 1, false).entries()).isEmpty();
        assertThat(requests.ownRequests(actor, org, 1, true).entries())
                .extracting(AccessRequests.OwnEntry::id).containsExactly(own);
        assertThat(requests.ownRequests(actor, org, 2, true).entries()).isEmpty();
        db.update("UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ? AND org_id = ?",
                UUID.randomUUID(), actor.issuer(), org);
        assertThat(requests.ownRequests(actor, org, 1, true).entries()).isEmpty();
        db.update("UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ? AND org_id = ?",
                attempt, actor.issuer(), org);


        when(connections.cloudPolicyEnabled()).thenReturn(true);
        when(connections.eligibility(org, actor, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, true, true));
        assertThat(requests.ownRequests(actor, org, 1, true).entries()).hasSize(1);
        when(connections.eligibility(org, actor, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, false, false));
        assertThatThrownBy(() -> requests.ownRequests(actor, org, 1, true))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
    }

    @Test
    void dashboardMatchesDestinationListsAndUsesCurrentReviewEligibility() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var role = authorise(reviewer, ConnectionApi.Role.OWNER);
        UUID own = datedRequest("Pending", Instant.now());
        db.update("UPDATE access_requests SET requester_id = ? WHERE id = ?", reviewer.userId(), own);
        datedRequest("Pending", Instant.now());
        datedRequest("Approved", Instant.now());
        var summary = requests.dashboard(reviewer, org);
        assertThat(summary.own().pending()).isEqualTo(requests.ownRequests(reviewer, org, 1, false).entries().size());
        assertThat(summary.review()).isEqualTo(new AccessRequests.Outstanding(
                requests.queue(reviewer, org, 1).entries().size(), requests.awaitingGrant(reviewer, org, 1).entries().size()));
        assertThat(summary.own()).isEqualTo(new AccessRequests.Outstanding(1, 0));
        assertThat(summary.review()).isEqualTo(new AccessRequests.Outstanding(1, 1));
        assertThat(summary.activity()).extracting(AccessRequests.Activity::state).contains("Approved");

        when(role.role()).thenReturn(ConnectionApi.Role.ADMIN);
        assertThat(requests.dashboard(reviewer, org)).isEqualTo(summary);
        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThat(requests.dashboard(reviewer, org)).isEqualTo(
                new AccessRequests.Dashboard(summary.own(), null, List.of(), false));

        when(role.role()).thenReturn(ConnectionApi.Role.OWNER);
        when(connections.cloudPolicyEnabled()).thenReturn(true);
        when(connections.eligibility(org, reviewer, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, true, true));
        assertThat(requests.dashboard(reviewer, org)).isEqualTo(
                new AccessRequests.Dashboard(summary.own(), null, List.of(), true));
        when(connections.eligibility(org, reviewer, attempt)).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThatThrownBy(() -> requests.dashboard(reviewer, org))
                .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        when(connections.requireMember(org, reviewer)).thenThrow(new AccessDeniedException("membership ended"));
        assertThatThrownBy(() -> requests.dashboard(reviewer, org)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void dashboardLimitsRecentActivityAndReflectsRetentionAndConnectionChanges() {
        var databaseConnections = OrganisationConnectionFixture.withDatabase(actor.issuer(), db, tx);
        doAnswer(invocation -> {
            databaseConnections.lockActive(invocation.getArgument(0));
            return null;
        }).when(connections).lockActive(any());
        Instant now = Instant.parse("2026-10-01T12:00:00Z");
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var role = authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID expired = datedRequest("Declined", now.minus(Duration.ofDays(90)));
        UUID fulfilled = datedRequest("Fulfilled", now.minusSeconds(1));
        assertThat(requests.dashboard(reviewer, org).activity()).extracting(AccessRequests.Activity::request)
                .contains(expired);
        new RequestRetention(db, Clock.fixed(now, ZoneOffset.UTC), actor.issuer(), Duration.ofDays(90), true).expire();
        assertThat(requests.dashboard(reviewer, org).activity()).extracting(AccessRequests.Activity::request)
                .containsOnly(fulfilled);
        for (int i = 0; i < 10; i++) datedRequest("Declined", now.minusSeconds(2 + i));
        assertThat(requests.dashboard(reviewer, org).activity()).hasSize(8);
        assertThat(requests.dashboard(reviewer, org).activity().getFirst().state()).isEqualTo("Fulfilled");

        String otherOrg = UUID.randomUUID().toString();
        UUID replacement = UUID.randomUUID();
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, ?, ?, ?, 'test', decode('00','hex'))
                """, actor.issuer(), otherOrg, attempt, UUID.randomUUID());
        when(connections.requireMember(otherOrg, reviewer)).thenReturn(
                new OrganisationConnections.Member(actor.issuer(), otherOrg, attempt, role));
        assertThat(requests.dashboard(reviewer, otherOrg).activity()).isEmpty();
        db.update("UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ? AND org_id = ?",
                replacement, actor.issuer(), org);
        assertThatThrownBy(() -> requests.dashboard(reviewer, org))
                .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        when(connections.requireMember(org, reviewer)).thenReturn(
                new OrganisationConnections.Member(actor.issuer(), org, replacement, role));
        assertThat(requests.dashboard(reviewer, org).activity()).hasSize(8);
    }

    @Test
    void workflowCursorContinuesAfterItsAnchorIsDeleted() {
        Instant date = Instant.parse("2026-10-01T12:00:00Z");
        for (int i = 0; i < 13; i++) datedRequest("Declined", date);
        db.update("UPDATE access_requests SET requester_id = ? WHERE issuer = ? AND org_id = ?",
                actor.userId(), actor.issuer(), org);
        var browserFirst = requests.ownRequests(actor, org, 1, true);
        var browserSecond = requests.ownRequests(actor, org, 2, true);
        var first = requests.workflowOwnRequests(actor, org, null, true);
        assertThat(first).isEqualTo(browserFirst);
        assertThat(first.hasNext()).isTrue();
        var last = first.entries().getLast();
        db.update("DELETE FROM access_requests WHERE id = ?", last.id());

        var continued = requests.workflowOwnRequests(actor, org,
                new AccessRequests.Position(last.submittedAt(), last.id()), true);
        assertThat(continued).isEqualTo(browserSecond);
        assertThat(continued.entries()).hasSize(1);
    }

    @Test
    void completedPagesKeepStableOrderWhenSubmissionTimesAndLabelsTie() {
        Instant now = Instant.parse("2026-10-01T12:00:00Z");
        Instant recent = now.minus(Duration.ofDays(30));
        for (int i = 0; i < 13; i++) datedRequest("Declined", recent);
        UUID expired = datedRequest("Declined", now.minus(Duration.ofDays(90)));
        db.update("UPDATE access_requests SET requester_id = ? WHERE issuer = ? AND org_id = ?",
                actor.userId(), actor.issuer(), org);
        var retention = new RequestRetention(db, Clock.fixed(now, ZoneOffset.UTC), actor.issuer(),
                Duration.ofDays(90), true);
        retention.expire();

        var first = requests.ownRequests(actor, org, 1, true);
        var second = requests.ownRequests(actor, org, 2, true);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.hasNext()).isFalse();
        assertThat(first.entries()).hasSize(12).doesNotContainAnyElementsOf(second.entries());
        assertThat(second.entries()).hasSize(1);
        assertThat(java.util.stream.Stream.concat(first.entries().stream(), second.entries().stream())
                .map(AccessRequests.OwnEntry::id)).doesNotContain(expired);
        assertThat(requests.ownRequests(actor, org, 3, true).entries()).isEmpty();
    }

    @Test
    void cloudChangesApplyBeforeReadingHistoryOrRecordingAnotherAction() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        var paid = new ConnectionApi.Eligibility(true, true, true, true);
        var export = new ConnectionApi.Eligibility(false, false, true, true);
        var expired = new ConnectionApi.Eligibility(false, false, false, false);
        when(connections.cloudPolicyEnabled()).thenReturn(true);
        when(connections.eligibility(org, actor, attempt)).thenReturn(paid);
        when(connections.eligibility(org, reviewer, attempt)).thenReturn(paid);
        UUID id = requests.submit(actor, org, "env", "private reason").open().id();
        assertThat(requests.detail(reviewer, id).canReview()).isTrue();
        requests.act(reviewer, id, APPROVE, null);

        when(connections.eligibility(org, actor, attempt)).thenReturn(export);
        when(connections.eligibility(org, reviewer, attempt)).thenReturn(export);
        assertThat(requests.inspect(actor, org, "env").canSubmit()).isFalse();
        assertThatThrownBy(() -> requests.submit(actor, org, "env", "retry"))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(requests.detail(actor, id).canWithdraw()).isTrue();
        assertThat(requests.queue(reviewer, org, 1).reviewAllowed()).isFalse();
        assertThatThrownBy(() -> requests.act(reviewer, id, DECLINE, null))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        requests.act(actor, id, WITHDRAW, null);
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Approved", "Withdrawn");

        when(connections.eligibility(org, actor, attempt)).thenReturn(expired);
        assertThatThrownBy(() -> requests.inspect(actor, org, "env")).isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThatThrownBy(() -> requests.detail(actor, id)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThatThrownBy(() -> requests.act(actor, id, WITHDRAW, null)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        when(connections.eligibility(org, reviewer, attempt)).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThatThrownBy(() -> requests.detail(reviewer, id)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThatThrownBy(() -> requests.queue(reviewer, org, 1)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, APPROVE, null)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThat(db.queryForObject("SELECT count(*) FROM request_history WHERE request_id = ?", Integer.class, id)).isEqualTo(3);
    }

    @Test
    void concurrentSubmissionsCommitOneRequestAndOneImmutableTransition() throws Exception {
        AccessRequests.Open open;
        try (var workers = Executors.newFixedThreadPool(2); Connection blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) {
                // Hold both inserts after their initial open request reads, forcing the unique index race.
                statement.execute("LOCK access_requests IN SHARE MODE");
                Callable<AccessRequests.Open> submit = () -> requests.submit(actor, org, "env", "handover").open();
                var first = workers.submit(submit);
                var second = workers.submit(submit);
                try {
                    var deadline = Instant.now().plus(Duration.ofSeconds(10));
                    int waiting;
                    do {
                        waiting = db.queryForObject("""
                                SELECT count(*) FROM pg_locks WHERE relation = 'access_requests'::regclass
                                AND mode = 'RowExclusiveLock' AND NOT granted
                                """, Integer.class);
                        if (waiting < 2) Thread.sleep(10);
                    } while (waiting < 2 && Instant.now().isBefore(deadline));
                    assertThat(waiting).isEqualTo(2);
                } finally {
                    blocker.rollback();
                }
                open = first.get(10, TimeUnit.SECONDS);
                assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(open);
            }
        }
        var detail = requests.detail(actor, open.id());
        assertThat(detail.request().reason()).isEqualTo("handover");
        assertThat(detail.history()).singleElement().satisfies(e -> {
            assertThat(e.state()).isEqualTo("Pending");
            assertThat(e.actor()).isEqualTo("alice");
        });
        for (String sql : new String[]{"UPDATE request_history SET state='Approved' WHERE request_id=?",
                "DELETE FROM request_history WHERE request_id=?"}) {
            assertThatThrownBy(() -> db.update(sql, open.id())).isInstanceOf(DataAccessException.class);
        }
        db.update("UPDATE access_requests SET state='Approved' WHERE id=?", open.id());
        assertThat(requests.submit(actor, org, "env", "replacement").open()).isEqualTo(new AccessRequests.Open(open.id(), "Approved"));
        ready(true, false, false);
        assertThat(requests.inspect(actor, org, "env").open().id()).isEqualTo(open.id());
        db.update("UPDATE access_requests SET state='Closed' WHERE id=?", open.id());
        ready(true, false, true);
        assertThat(requests.submit(actor, org, "env", null).open().id()).isNotEqualTo(open.id());
        db.update("DELETE FROM access_requests WHERE id=?", open.id());
        assertThat(db.queryForObject("SELECT count(*) FROM request_history WHERE request_id=?", Integer.class, open.id())).isZero();
    }

    @Test
    void checksReadinessAgainAndWithholdsUnavailableOrUnpublishedEnvironments() throws Exception {
        assertThat(requests.inspect(actor, org, "env").canSubmit()).isTrue();
        ready(true, false, false);
        assertThat(requests.submit(actor, org, "env", null).reviewerAvailable()).isFalse();
        ready(true, true, true);
        assertThat(requests.submit(actor, org, "env", null).grantPresent()).isTrue();
        ready(false, false, true);
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(AccessDeniedException.class);
        when(connections.readiness(org, actor, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(attempt, Optional.empty()));
        assertThatThrownBy(() -> requests.inspect(actor, org, "env")).isInstanceOf(AccessRequests.Missing.class);
        ready(true, false, true);
        db.update("UPDATE environment_publications SET published=false WHERE org_id=?", org);
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(AccessRequests.Missing.class);
        when(connections.readiness(org, actor, "env")).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThat(db.queryForObject("SELECT count(*) FROM access_requests WHERE org_id=?", Integer.class, org)).isZero();
    }

    @Test
    void enforcesReasonLimitsAndViewerScope() throws Exception {
        for (String bad : new String[]{"x".repeat(501), "nul\0byte"}) {
            assertThat(requests.submit(actor, org, "env", bad).problem()).isNotBlank();
        }
        String reason = "🌱".repeat(500);
        UUID id = requests.submit(actor, org, "env", reason).open().id();
        var viewer = new SottoIdentity(actor.issuer(), "bob");
        var role = authorise(viewer, ConnectionApi.Role.ADMIN);
        assertThat(requests.detail(viewer, id).request().reason()).isEqualTo(reason);
        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> requests.detail(viewer, id)).isInstanceOf(AccessRequests.Missing.class);
        ready(false, false, true);
        assertThatThrownBy(() -> requests.detail(actor, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> requests.detail(new SottoIdentity("https://other.test", "alice"), id))
                .isInstanceOf(AccessRequests.Missing.class);
    }

    @Test
    void browserLineBreaksCountAsOneCharacterOfTheReason() throws Exception {
        String firstLine = "x".repeat(498);
        for (String overlong : new String[]{firstLine + "\r\nxx", firstLine + "\nxx"}) {
            assertThat(requests.submit(actor, org, "env", overlong).problem()).isNotBlank();
        }
        UUID id = requests.submit(actor, org, "env", firstLine + "\r\nx").open().id();
        assertThat(requests.detail(actor, id).request().reason()).isEqualTo(firstLine + "\nx");
    }

    @Test
    void workflowRetriesReturnCommittedResultsAndExpireWithTheRequest() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var role = authorise(reviewer, ConnectionApi.Role.ADMIN);
        var submissionKey = UUID.randomUUID();
        var decisionKey = UUID.randomUUID();
        var pending = requests.workflowSubmit(actor, org, "env", submissionKey, "handover\r\ncontext");
        assertThat(pending.state()).isEqualTo("Pending");
        assertThat(requests.workflowSubmit(actor, org, "env", submissionKey, "handover\ncontext")).isEqualTo(pending);
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", submissionKey, "changed"))
                .isInstanceOf(AccessRequests.WorkflowConflict.class);
        var decision = requests.workflowAct(reviewer, pending.id(), decisionKey, DECLINE, "Pending", "try again");
        assertThat(decision.state()).isEqualTo("Declined");
        assertThat(requests.workflowAct(reviewer, pending.id(), decisionKey, DECLINE, "Pending", "try again")).isEqualTo(decision);
        assertThat(requests.workflowSubmit(actor, org, "env", submissionKey, "handover\r\ncontext")).isEqualTo(pending);
        assertThatThrownBy(() -> requests.workflowAct(reviewer, pending.id(), decisionKey, DECLINE, "Pending", "changed"))
                .isInstanceOf(AccessRequests.WorkflowConflict.class);
        assertThatThrownBy(() -> requests.workflowAct(reviewer, pending.id(), UUID.randomUUID(), APPROVE, "Pending", null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        fault -> assertThat(fault.state()).isEqualTo("Declined"));
        assertThat(db.queryForList("""
                SELECT actor_id || ':' || client_source FROM request_history WHERE request_id = ? ORDER BY id
                """, String.class, pending.id())).containsExactly("alice:workflow_api", "reviewer:workflow_api");
        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> requests.workflowAct(reviewer, pending.id(), decisionKey, DECLINE, "Pending", "try again"))
                .isInstanceOf(AccessRequests.Missing.class);

        db.update("DELETE FROM access_requests WHERE id = ?", pending.id());
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_action_retries WHERE request_id = ?",
                Integer.class, pending.id())).isZero();
        assertThat(requests.workflowSubmit(actor, org, "env", submissionKey, "handover\ncontext").id())
                .isNotEqualTo(pending.id());
    }

    @Test
    void retainedSubmissionReplaysAfterUnpublicationWithoutAcceptingNewWork() {
        UUID key = UUID.randomUUID();
        var original = requests.workflowSubmit(actor, org, "env", key, null);
        db.update("UPDATE environment_publications SET published=false WHERE issuer=? AND org_id=?",
                actor.issuer(), org);
        when(connections.readiness(org, actor, "env")).thenReturn(
                new OrganisationConnections.ReadinessCheck(attempt, Optional.empty()));
        assertThat(requests.workflowSubmit(actor, org, "env", key, null)).isEqualTo(original);
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", UUID.randomUUID(), null))
                .isInstanceOf(AccessRequests.Missing.class);
        when(connections.requireMember(org, actor)).thenThrow(new AccessDeniedException("membership ended"));
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", key, null))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void rechecksForAReceiptCommittedBeforeThePublicationCheckFails() throws Exception {
        UUID key = UUID.randomUUID();
        var result = new java.util.concurrent.atomic.AtomicReference<AccessRequests.Open>();
        var ready = new OrganisationConnections.ReadinessCheck(attempt,
                Optional.of(new ConnectionApi.Readiness(true, false, true)));
        when(connections.readiness(org, actor, "env")).thenAnswer(call -> {
            doReturn(ready).when(connections).readiness(org, actor, "env");
            result.set(requests.workflowSubmit(actor, org, "env", key, null));
            db.update("UPDATE environment_publications SET published=false WHERE issuer=? AND org_id=?",
                    actor.issuer(), org);
            return ready;
        });
        assertThat(requests.workflowSubmit(actor, org, "env", key, null)).isEqualTo(result.get());
    }

    @Test
    void freshSubmissionKeysCannotGrowReceiptsWithoutBound() {
        UUID firstKey = UUID.randomUUID();
        var original = requests.workflowSubmit(actor, org, "env", firstKey, null);
        for (int i = 1; i < 8; i++) {
            assertThat(requests.workflowSubmit(actor, org, "env", UUID.randomUUID(), null)).isEqualTo(original);
        }
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", UUID.randomUUID(), null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        failure -> assertThat(failure.state()).isEqualTo("Pending"));
        assertThat(requests.workflowSubmit(actor, org, "env", firstKey, null)).isEqualTo(original);
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_action_retries WHERE request_id = ?",
                Integer.class, original.id())).isEqualTo(8);
    }

    @Test
    void exportOnlyEligibilityPermitsOwnWithdrawalAndDeniesSubmissionAndReview() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        when(connections.cloudPolicyEnabled()).thenReturn(true);
        var export = new ConnectionApi.Eligibility(false, false, true, true);
        when(connections.eligibility(eq(org), any(), eq(attempt))).thenReturn(export);
        assertThatThrownBy(() -> requests.workflowSubmit(actor, org, "env", UUID.randomUUID(), null))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThatThrownBy(() -> requests.workflowAct(reviewer, id, UUID.randomUUID(), APPROVE, "Pending", null))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(requests.workflowAct(actor, id, UUID.randomUUID(), WITHDRAW, "Pending", null).state())
                .isEqualTo("Withdrawn");
    }

    @Test
    void workflowReviewerDecisionsHandOffWithoutConsumingTheKey() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, review_instructions, author_id)
                VALUES (?, ?, 'env', 1, 'Confirm the change window.', 'reviewer')
                """, actor.issuer(), org);
        var delegation = mock(WorkflowDelegation.class);
        String token = "a".repeat(43);
        when(delegation.authenticateForAction(token)).thenReturn(reviewer);
        var mvc = MockMvcBuilders.standaloneSetup(new WorkflowActionController(delegation, requests)).build();

        for (var action : List.of(APPROVE, DECLINE)) {
            UUID id = requests.submit(actor, org, "env", null).open().id();
            var key = UUID.randomUUID();
            mvc.perform(post("/access/api/workflow/v1/requests/" + id + "/actions").contextPath("/access")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"action":"%s","expectedState":"Pending"}
                                    """.formatted(action == APPROVE ? "approve" : "decline")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("conflict"))
                    .andExpect(jsonPath("$.currentState").value("Pending"))
                    .andExpect(jsonPath("$.browserPath").value("/access/requests/" + id));
            assertThat(requests.detail(reviewer, id).history()).extracting(AccessRequests.Event::state)
                    .containsExactly("Pending");
            assertThat(db.queryForObject("SELECT count(*) FROM workflow_action_retries WHERE retry_key = ?", Long.class, key))
                    .isZero();
            assertThat(requests.act(reviewer, id, action, null)).isTrue();
            if (action == APPROVE) assertThat(requests.act(actor, id, WITHDRAW, null)).isTrue();
        }
    }

    @Test
    void workflowCustomInstructionsHandOffWhileCommittedSubmissionsStillReplay() throws Exception {
        var retainedKey = UUID.randomUUID();
        var original = requests.workflowSubmit(actor, org, "env", retainedKey, null);
        assertThat(requests.act(actor, original.id(), WITHDRAW, null)).isTrue();
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, review_instructions, author_id)
                VALUES (?, ?, 'env', 1, 'Confirm the change window.', 'reviewer')
                """, actor.issuer(), org);
        assertThat(requests.workflowSubmit(actor, org, "env", retainedKey, null)).isEqualTo(original);

        var delegation = mock(WorkflowDelegation.class);
        String token = "a".repeat(43);
        when(delegation.authenticateForAction(token)).thenReturn(actor);
        var mvc = MockMvcBuilders.standaloneSetup(new WorkflowActionController(delegation, requests)).build();
        var key = UUID.randomUUID();
        String path = "/orgs/" + org + "/environments/env";
        mvc.perform(post("/access/api/workflow/v1" + path + "/requests").contextPath("/access")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.currentState").hasJsonPath())
                .andExpect(jsonPath("$.currentState").isEmpty())
                .andExpect(jsonPath("$.browserPath").value("/access" + path));
        assertThat(requests.inspect(actor, org, "env").open()).isNull();
        assertThat(db.queryForObject("SELECT count(*) FROM workflow_action_retries WHERE retry_key = ?", Long.class, key))
                .isZero();
        assertThat(requests.submit(actor, org, "env", null, null, 1).open().state()).isEqualTo("Pending");
    }

    @Test
    void workflowApprovalRacesBrowserWithdrawalWithoutOverwritingIt() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        var outcomes = race(id, () -> {
            try {
                requests.workflowAct(reviewer, id, UUID.randomUUID(), APPROVE, "Pending", null);
                return true;
            } catch (AccessRequests.WorkflowConflict stale) {
                assertThat(stale.state()).isEqualTo("Withdrawn");
                return false;
            }
        }, () -> requests.act(actor, id, WITHDRAW, null));
        assertThat(outcomes.getLast()).isTrue();
        var detail = requests.detail(actor, id);
        assertThat(detail.request().state()).isEqualTo("Withdrawn");
        assertThat(detail.history()).extracting(AccessRequests.Event::state).containsOnlyOnce("Withdrawn");
    }

    @Test
    void reconciliationObservesAnApprovalCommittedWhileItChecksTheGrant() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        UUID key = UUID.randomUUID();
        when(connections.checkGrant(org, "env", "alice")).thenAnswer(call -> {
            assertThat(requests.workflowAct(reviewer, id, key, APPROVE, "Pending", null).state()).isEqualTo("Approved");
            return new GrantCheck(attempt, GRANTED);
        });
        worker(Instant.now().plusSeconds(10)).checkDue();
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Approved", "Fulfilled");
        assertThat(requests.workflowAct(reviewer, id, key, APPROVE, "Pending", null).state()).isEqualTo("Approved");
        assertThatThrownBy(() -> requests.workflowAct(reviewer, id, UUID.randomUUID(), APPROVE, "Pending", null))
                .isInstanceOfSatisfying(AccessRequests.WorkflowConflict.class,
                        fault -> assertThat(fault.state()).isEqualTo("Fulfilled"));
    }

    @Test
    void onlyAnotherReviewerCanDecideAndOnlyTheRequesterCanWithdraw() throws Exception {
        UUID id = requests.submit(actor, org, "env", "deploy").open().id();
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var scope = authorise(reviewer, ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> requests.queue(reviewer, org, 1)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> requests.awaitingGrant(reviewer, org, 1)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, APPROVE, null)).isInstanceOf(AccessRequests.Missing.class);
        when(scope.role()).thenReturn(ConnectionApi.Role.ADMIN);
        authorise(actor, ConnectionApi.Role.OWNER);
        assertThat(requests.queue(actor, org, 1).entries()).isEmpty();
        assertThat(requests.queue(reviewer, org, 1).entries()).extracting(AccessRequests.QueueEntry::id).containsExactly(id);
        assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).isEmpty();
        assertThatThrownBy(() -> requests.act(actor, id, DECLINE, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, WITHDRAW, null)).isInstanceOf(AccessDeniedException.class);

        ready(true, false, false);
        assertThat(requests.detail(actor, id).needsReviewer()).isTrue();
        ready(true, false, true);
        requests.act(reviewer, id, APPROVE, null);
        requests.act(reviewer, id, DECLINE, null);
        var approved = requests.detail(actor, id);
        assertThat(approved.request().state()).isEqualTo("Approved");
        assertThat(approved.canWithdraw()).isTrue();
        assertThat(requests.queue(reviewer, org, 1).entries()).isEmpty();
        assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).extracting(AccessRequests.QueueEntry::id).containsExactly(id);
        assertThat(requests.awaitingGrant(actor, org, 1).entries()).isEmpty();
        assertThat(requests.act(actor, id, WITHDRAW, null)).isTrue();
        assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).isEmpty();
        assertThat(requests.act(actor, id, WITHDRAW, null)).isFalse();
        var withdrawn = requests.detail(reviewer, id);
        assertThat(withdrawn.request().state()).isEqualTo("Withdrawn");
        assertThat(withdrawn.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved", "Withdrawn");
        assertThat(withdrawn.history()).extracting(AccessRequests.Event::actor).containsExactly("alice", "reviewer", "alice");
    }

    @Test
    void pendingAndAwaitingGrantQueuesOrderRequestsBySubmissionAcrossPages() {
        authorise(actor, ConnectionApi.Role.OWNER);
        requests.submit(actor, org, "env", null);
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < 13; i++) {
            var other = new SottoIdentity(actor.issuer(), "member" + i);
            when(connections.readiness(org, other, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(attempt,
                    Optional.of(new ConnectionApi.Readiness(true, false, true))));
            ids.add(requests.submit(other, org, "env", null).open().id());
        }
        var first = requests.queue(actor, org, 1);
        assertThat(first.hasNext()).isTrue();
        assertThat(first.entries()).extracting(AccessRequests.QueueEntry::id).containsExactlyElementsOf(ids.subList(0, 12));
        var second = requests.queue(actor, org, 2);
        assertThat(second.hasNext()).isFalse();
        assertThat(second.entries()).extracting(AccessRequests.QueueEntry::id).containsExactly(ids.getLast());

        for (UUID id : ids.reversed()) requests.act(actor, id, APPROVE, null);
        assertThat(requests.queue(actor, org, 1).entries()).isEmpty();
        assertApprovedPage(first, requests.awaitingGrant(actor, org, 1));
        assertApprovedPage(second, requests.awaitingGrant(actor, org, 2));
    }

    private void assertApprovedPage(AccessRequests.QueuePage pending, AccessRequests.QueuePage approved) {
        assertThat(approved.hasNext()).isEqualTo(pending.hasNext());
        assertThat(approved.reviewAllowed()).isEqualTo(pending.reviewAllowed());
        var expected = pending.entries().stream().map(entry -> {
            var decision = requests.detail(actor, entry.id()).history().getLast();
            assertThat(decision.state()).isEqualTo("Approved");
            assertThat(decision.at()).isAfter(entry.submittedAt());
            return new AccessRequests.QueueEntry(entry.id(), entry.label(), entry.requester(), entry.submittedAt(), decision.at());
        }).toList();
        assertThat(approved.entries()).containsExactlyElementsOf(expected);
    }

    @Test
    void requesterCanWithdrawWhenOnlyReviewerAvailabilityIsUnavailable() {
        UUID id = requests.submit(actor, org, "env", null).open().id();
        when(connections.readiness(org, actor, "env")).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThat(requests.detail(actor, id).canWithdraw()).isTrue();
        when(connections.requireMember(org, actor)).thenThrow(new AccessDeniedException("membership removed"));
        assertThatThrownBy(() -> requests.detail(actor, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> requests.act(actor, id, WITHDRAW, null)).isInstanceOf(AccessRequests.Missing.class);
    }

    @Test
    void competingReviewsAndWithdrawalsSerialiseOnTheRequest() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID first = requests.submit(actor, org, "env", null).open().id();
        var reviews = race(first, () -> requests.act(reviewer, first, APPROVE, null), () -> requests.act(reviewer, first, DECLINE, null));
        assertThat(reviews).containsExactlyInAnyOrder(true, false);
        var decided = requests.detail(actor, first);
        assertThat(decided.request().state()).isIn("Approved", "Declined");
        assertThat(decided.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", decided.request().state());
        requests.act(actor, first, WITHDRAW, null);

        UUID second = requests.submit(actor, org, "env", null).open().id();
        race(second, () -> requests.act(reviewer, second, APPROVE, null), () -> requests.act(actor, second, WITHDRAW, null));
        var withdrawn = requests.detail(actor, second);
        assertThat(withdrawn.request().state()).isEqualTo("Withdrawn");
        assertThat(withdrawn.history().stream().map(AccessRequests.Event::state).toList()).isIn(
                List.of("Pending", "Withdrawn"), List.of("Pending", "Approved", "Withdrawn"));
    }

    @Test
    void onlyTheWinningDeclineRecordsItsNote() throws Exception {
        var firstReviewer = new SottoIdentity(actor.issuer(), "first-reviewer");
        var secondReviewer = new SottoIdentity(actor.issuer(), "second-reviewer");
        authorise(firstReviewer, ConnectionApi.Role.ADMIN);
        authorise(secondReviewer, ConnectionApi.Role.OWNER);
        UUID id = requests.submit(actor, org, "env", "Test the deployment").open().id();
        String firstNote = "📌".repeat(498) + "\nA";
        String secondNote = "📌".repeat(498) + "\nB";

        var results = race(id,
                () -> requests.act(firstReviewer, id, DECLINE, firstNote.replace("\n", "\r\n")),
                () -> requests.act(secondReviewer, id, DECLINE, secondNote.replace("\n", "\r\n")));

        assertThat(results).containsExactlyInAnyOrder(true, false);
        var detail = requests.detail(actor, id);
        assertThat(detail.request().reason()).isEqualTo("Test the deployment");
        assertThat(detail.request().state()).isEqualTo("Declined");
        assertThat(detail.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Declined");
        assertThat(detail.history().getFirst().declineNote()).isNull();
        var decision = detail.history().getLast();
        assertThat(decision.actor()).isEqualTo((results.getFirst() ? firstReviewer : secondReviewer).userId());
        assertThat(decision.declineNote()).isEqualTo(results.getFirst() ? firstNote : secondNote);
    }

    @Test
    void anInvalidNoteLeavesTheRequestPendingAndABlankNoteCanBeOmitted() {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID id = requests.submit(actor, org, "env", null).open().id();

        for (String invalid : List.of("x".repeat(501), "line\u0000break")) {
            assertThatThrownBy(() -> requests.act(reviewer, id, DECLINE, invalid))
                    .isInstanceOf(AccessRequests.InvalidDeclineNote.class);
        }
        var pending = requests.detail(actor, id);
        assertThat(pending.request().state()).isEqualTo("Pending");
        assertThat(pending.history()).extracting(AccessRequests.Event::state).containsExactly("Pending");

        assertThat(requests.act(reviewer, id, DECLINE, " \r\n\t ")).isTrue();
        assertThat(requests.detail(actor, id).history().getLast().declineNote()).isNull();
    }

    private List<Boolean> race(UUID id, Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        try (var workers = Executors.newFixedThreadPool(2); var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT id FROM access_requests WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, id);
                lock.executeQuery().close();
                var left = workers.submit(first);
                var right = workers.submit(second);
                try {
                    var deadline = Instant.now().plusSeconds(10);
                    int waiting;
                    do {
                        waiting = db.queryForObject("""
                                SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()
                                AND wait_event_type = 'Lock' AND query LIKE '%access_requests%'
                                """, Integer.class);
                        if (waiting < 2) Thread.sleep(10);
                    } while (waiting < 2 && Instant.now().isBefore(deadline));
                    assertThat(waiting).isEqualTo(2);
                } finally {
                    blocker.rollback();
                }
                return List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void editingAnEnvironmentLabelOnlyChangesTheLabelForFutureRequests() throws Exception {
        var manager = new SottoIdentity(actor.issuer(), "manager");
        publicationManager(manager, ConnectionApi.Role.ADMIN);
        var teammate = new SottoIdentity(actor.issuer(), "teammate");
        var newcomer = new SottoIdentity(actor.issuer(), "newcomer");
        var eligible = new OrganisationConnections.ReadinessCheck(attempt,
                Optional.of(new ConnectionApi.Readiness(true, false, true)));
        when(connections.readiness(org, teammate, "env")).thenReturn(eligible);
        when(connections.readiness(org, newcomer, "env")).thenReturn(eligible);
        UUID pending = requests.submit(actor, org, "env", "handover").open().id();
        UUID approved = requests.submit(teammate, org, "env", "release").open().id();
        assertThat(requests.act(manager, approved, APPROVE, null)).isTrue();
        var pendingBefore = requests.detail(manager, pending);
        var approvedBefore = requests.detail(manager, approved);
        var preview = publication.preview(manager, org, "env");
        var environmentPath = "/orgs/" + org + "/environments/env";
        var mvc = MockMvcBuilders.standaloneSetup(CatalogueViewFixture.controller(connections, db, tx))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();

        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(manager, null, List.of()));
        try {
            mvc.perform(post(environmentPath + "/edit-label").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .param("version", Long.toString(preview.version())).param("label", "Payments staging"))
                    .andExpect(status().isSeeOther()).andExpect(header().string("Location", environmentPath));
        } finally {
            SecurityContextHolder.clearContext();
        }

        assertThat(requests.inspect(actor, org, "env").label()).isEqualTo("Payments staging");
        assertThatThrownBy(() -> publication.confirm(manager, org, "env", preview.version()))
                .isInstanceOf(AccessRequests.Missing.class);
        assertThat(requests.detail(manager, pending)).isEqualTo(pendingBefore);
        assertThat(requests.detail(manager, approved)).isEqualTo(approvedBefore);
        UUID newRequest = requests.submit(newcomer, org, "env", "new request").open().id();
        assertThat(requests.detail(manager, newRequest).request().label()).isEqualTo("Payments staging");
    }

    @Test
    void unpublicationClosesOnlyOpenRequestsAndPreservesTheirHistory() throws Failure {
        var manager = new SottoIdentity(actor.issuer(), "manager");
        var role = publicationManager(manager, ConnectionApi.Role.ADMIN);
        UUID declined = requests.submit(actor, org, "env", null).open().id();
        requests.act(manager, declined, DECLINE, null);
        UUID approved = requests.submit(actor, org, "env", "release").open().id();
        requests.act(manager, approved, APPROVE, null);
        var other = new SottoIdentity(actor.issuer(), "teammate");
        when(connections.readiness(org, other, "env")).thenReturn(new OrganisationConnections.ReadinessCheck(attempt,
                Optional.of(new ConnectionApi.Readiness(true, false, true))));
        UUID pending = requests.submit(other, org, "env", null).open().id();
        String otherOrg = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                SELECT issuer, ?, active_attempt, connection_id, key_id, credential FROM organisation_connections WHERE org_id=?
                """, otherOrg, org);
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'env', 'Other team')",
                actor.issuer(), otherOrg);
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'other', 'Other environment')",
                actor.issuer(), org);
        var eligible = new OrganisationConnections.ReadinessCheck(attempt, Optional.of(new ConnectionApi.Readiness(true, false, true)));
        when(connections.readiness(otherOrg, actor, "env")).thenReturn(eligible);
        when(connections.readiness(org, actor, "other")).thenReturn(eligible);
        UUID otherTeam = requests.submit(actor, otherOrg, "env", null).open().id();
        UUID otherEnv = requests.submit(actor, org, "other", null).open().id();
        when(connections.requireMember(otherOrg, manager))
                .thenReturn(new OrganisationConnections.Member(actor.issuer(), otherOrg, attempt, role));
        assertThat(requests.act(manager, otherTeam, APPROVE, null)).isTrue();

        assertThat(requests.awaitingGrant(manager, org, 1).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(approved);
        var preview = publication.preview(manager, org, "env");
        assertThat(preview.pending()).isOne();
        assertThat(preview.approved()).isOne();

        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> publication.preview(manager, org, "env")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> publication.confirm(manager, org, "env", preview.version())).isInstanceOf(AccessDeniedException.class);
        when(role.role()).thenReturn(ConnectionApi.Role.OWNER);
        publication.confirm(manager, org, "env", preview.version());
        publication.confirm(manager, org, "env", preview.version());
        assertThat(requests.awaitingGrant(manager, org, 1).entries()).isEmpty();
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> publication.preview(manager, org, "env")).isInstanceOf(AccessRequests.Missing.class);
        assertThat(requests.awaitingGrant(manager, otherOrg, 1).entries()).extracting(AccessRequests.QueueEntry::id)
                .containsExactly(otherTeam);
        assertThat(requests.detail(actor, otherEnv).request().state()).isEqualTo("Pending");
        var history = requests.detail(actor, approved);
        assertThat(history.request().state()).isEqualTo("Closed");
        assertThat(history.request().reason()).isEqualTo("release");
        assertThat(history.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved", "Closed");
        assertThat(history.history().getLast().closureReason()).isEqualTo("This environment is no longer accepting requests.");
        assertThat(history.history().getLast().actor()).isEqualTo(manager.userId());
        assertThat(requests.detail(manager, pending).history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Closed");
        assertThat(requests.detail(actor, declined).history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Declined");
    }

    @Test
    void cloudConfirmationRequiresAnExplicitCurrentUnpublishDecision() throws Failure {
        var manager = new SottoIdentity(actor.issuer(), "cloud-manager");
        publicationManager(manager, ConnectionApi.Role.ADMIN);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        when(connections.cloudPolicyEnabled()).thenReturn(true);
        var allowed = new ConnectionApi.Eligibility(true, true, true, true, true, true, true);
        when(connections.eligibility(org, manager, attempt))
                .thenReturn(new ConnectionApi.Eligibility(true, true, true, true, true, true, false));
        assertThatThrownBy(() -> publication.preview(manager, org, "env")).isInstanceOf(AccessDeniedException.class);

        when(connections.eligibility(org, manager, attempt)).thenReturn(allowed);
        var preview = publication.preview(manager, org, "env");
        assertThat(preview.pending()).isOne();
        when(connections.eligibility(org, manager, attempt))
                .thenReturn(new ConnectionApi.Eligibility(false, false, true, true));
        assertThatThrownBy(() -> publication.confirm(manager, org, "env", preview.version()))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(db.queryForObject("SELECT published FROM environment_publications WHERE org_id = ?", Boolean.class, org)).isTrue();
        assertThat(db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, id)).isEqualTo("Pending");

        when(connections.eligibility(org, manager, attempt)).thenReturn(allowed);
        publication.confirm(manager, org, "env", preview.version());
        publication.confirm(manager, org, "env", preview.version());
        assertThat(db.queryForList("SELECT state FROM request_history WHERE request_id = ? ORDER BY id", String.class, id))
                .containsExactly("Pending", "Closed");
    }

    @Test
    void unpublicationRequiresCurrentEnvironmentOwnershipEvenAfterPreview() throws Failure {
        var scope = publicationManager(actor, ConnectionApi.Role.OWNER);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        var preview = publication.preview(actor, org, "env");

        when(scope.ownsEnvironment("env")).thenReturn(false);
        assertThatThrownBy(() -> publication.preview(actor, org, "env")).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> publication.confirm(actor, org, "env", preview.version()))
                .isInstanceOf(AccessRequests.Missing.class);

        when(scope.ownsEnvironment("env")).thenThrow(mock(Failure.class));
        assertThatThrownBy(() -> publication.preview(actor, org, "env"))
                .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThatThrownBy(() -> publication.confirm(actor, org, "env", preview.version()))
                .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);

        doReturn(true).when(scope).ownsEnvironment("env");
        assertThat(publication.preview(actor, org, "env")).isEqualTo(preview);
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state).containsExactly("Pending");
    }

    @Test
    void aFailedClosureEntryRollsBackBothUnpublicationAndRequestClosure() throws Failure {
        publicationManager(actor, ConnectionApi.Role.OWNER);
        UUID id = requests.submit(actor, org, "env", null).open().id();
        var preview = publication.preview(actor, org, "env");
        db.execute("ALTER TABLE request_history ADD CONSTRAINT reject_closure CHECK (state <> 'Closed') NOT VALID");
        try {
            assertThatThrownBy(() -> publication.confirm(actor, org, "env", preview.version())).isInstanceOf(DataAccessException.class);
            assertThat(publication.preview(actor, org, "env")).isEqualTo(preview);
            assertThat(requests.detail(actor, id).request().state()).isEqualTo("Pending");
        } finally {
            db.execute("ALTER TABLE request_history DROP CONSTRAINT reject_closure");
        }
    }

    @Test
    void aSubmissionHoldingThePublicationLockIsIncludedInClosure() throws Exception {
        var repeatable = new TransactionTemplate(tx.getTransactionManager());
        repeatable.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        publication = new EnvironmentUnpublication(connections, db, repeatable);
        publicationManager(actor, ConnectionApi.Role.OWNER);
        var preview = publication.preview(actor, org, "env");
        assertThat(preview.pending()).isZero();
        try (var worker = Executors.newSingleThreadExecutor()) {
            record Submitted(UUID id, Future<?> confirmation) {}
            var winner = tx.execute(status -> {
                UUID id = requests.submit(actor, org, "env", null).open().id();
                var confirm = worker.submit(() -> publication.confirm(actor, org, "env", preview.version()));
                awaitBlockedByThisTransaction();
                return new Submitted(id, confirm);
            });
            winner.confirmation().get(10, TimeUnit.SECONDS);
            assertThat(requests.detail(actor, winner.id()).history()).extracting(AccessRequests.Event::state)
                    .containsExactly("Pending", "Closed");
        }
    }

    @Test
    void anUnpublicationHoldingThePublicationLockRejectsWaitingSubmissions() throws Exception {
        publicationManager(actor, ConnectionApi.Role.OWNER);
        var preview = publication.preview(actor, org, "env");
        try (var worker = Executors.newSingleThreadExecutor()) {
            var waiting = tx.execute(status -> {
                publication.confirm(actor, org, "env", preview.version());
                var submit = worker.submit(() -> requests.submit(actor, org, "env", null));
                awaitBlockedByThisTransaction();
                return submit;
            });
            assertThatThrownBy(() -> waiting.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(AccessRequests.Missing.class);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM access_requests WHERE org_id=?", Integer.class, org)).isZero();
    }

    private void awaitBlockedByThisTransaction() {
        var deadline = Instant.now().plusSeconds(10);
        do {
            boolean waiting = Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                    """, Boolean.class));
            if (waiting) return;
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } while (Instant.now().isBefore(deadline));
        fail("Expected a second transaction to be waiting on the publication lock");
    }

    @Test
    void anObservationHonoursDecisionsMadeWhileTheLookupWasInFlight() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        publicationManager(reviewer, ConnectionApi.Role.ADMIN);
        var granted = new GrantCheck(attempt, GRANTED);
        UUID approved = requests.submit(actor, org, "env", null).open().id();
        when(connections.checkGrant(org, "env", "alice")).thenAnswer(call -> {
            requests.act(reviewer, approved, APPROVE, null);
            assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).extracting(AccessRequests.QueueEntry::id)
                    .containsExactly(approved);
            return granted;
        });
        Instant now = Instant.now().plusSeconds(10);
        worker(now).checkDue();
        var history = requests.detail(actor, approved).history();
        assertThat(history).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved", "Fulfilled");
        assertThat(requests.awaitingGrant(reviewer, org, 1).entries()).isEmpty();
        assertThat(history.get(1).actor()).isEqualTo("reviewer");
        assertThat(history.getLast().actor()).isNull();

        UUID withdrawn = requests.submit(actor, org, "env", null).open().id();
        doAnswer(call -> {
            requests.act(actor, withdrawn, WITHDRAW, null);
            return granted;
        }).when(connections).checkGrant(org, "env", "alice");
        worker(now).checkDue();
        assertThat(requests.detail(actor, withdrawn).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Withdrawn");

        UUID closed = requests.submit(actor, org, "env", null).open().id();
        var preview = publication.preview(reviewer, org, "env");
        doAnswer(call -> {
            publication.confirm(reviewer, org, "env", preview.version());
            return granted;
        }).when(connections).checkGrant(org, "env", "alice");
        worker(now).checkDue();
        assertThat(requests.detail(actor, closed).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Closed");
    }

    @Test
    void aRestartRetriesUnknownFactsAndSupersedesObservationsFromEarlierChecks() {
        UUID id = requests.submit(actor, org, "env", null).open().id();
        Instant now = Instant.now().plusSeconds(10);
        when(connections.checkGrant(org, "env", "alice"))
                .thenThrow(new OrganisationConnections.MetadataUnavailable())
                .thenAnswer(call -> {
                    // This lookup outlives its deadline. A restarted worker checks again and observes no grant.
                    worker(now.plusSeconds(120)).checkDue();
                    return new GrantCheck(attempt, GRANTED);
                })
                .thenReturn(new GrantCheck(attempt, ABSENT), new GrantCheck(UUID.randomUUID(), REQUESTER_LEFT),
                        new GrantCheck(attempt, GRANTED));
        worker(now).checkDue();
        worker(now.plusSeconds(59)).checkDue();
        verify(connections).checkGrant(org, "env", "alice");
        worker(now.plusSeconds(60)).checkDue();
        worker(now.plusSeconds(180)).checkDue(); // Observation from a different connection attempt.
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state).containsExactly("Pending");
        worker(now.plusSeconds(240)).checkDue();
        worker(now.plusSeconds(300)).checkDue();
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Access already granted");
    }

    @Test
    void failedChecksYieldToTheNextDueRequestsAcrossRestarts() {
        db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, state)
                SELECT gen_random_uuid(), ?, ?, 'env', 'user' || i, 'Payments', 'Pending' FROM generate_series(1, 17) i
                """, actor.issuer(), org);
        var seen = new ArrayList<String>();
        when(connections.checkGrant(eq(org), eq("env"), anyString())).thenAnswer(call -> {
            seen.add(call.getArgument(2));
            throw new OrganisationConnections.MetadataUnavailable();
        });
        Instant now = Instant.now().plusSeconds(10);
        worker(now).checkDue();
        assertThat(seen).hasSize(16).doesNotHaveDuplicates();
        worker(now).checkDue();
        assertThat(seen).hasSize(17).doesNotHaveDuplicates();
    }

    private RequestReconciliation worker(Instant time) {
        return new RequestReconciliation(db, connections, Clock.fixed(time, ZoneOffset.UTC), actor.issuer(), Duration.ofMinutes(1));
    }

    @Test
    void historyExpiresFromTheTerminalEventEvenWhenTheOrganisationIsDisconnected() {
        Instant now = Instant.parse("2026-10-01T12:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        Instant boundary = now.minus(Duration.ofDays(90));
        var expired = List.of("Declined", "Withdrawn", "Fulfilled", "Access already granted", "Closed").stream()
                .map(state -> datedRequest(state, boundary)).toList();
        UUID recent = datedRequest("Closed", boundary.plusSeconds(1));
        UUID pending = datedRequest("Pending", boundary);
        UUID approved = datedRequest("Approved", boundary);
        db.update("""
                UPDATE organisation_connections SET connection_id = NULL, active_attempt = NULL, key_id = NULL, credential = NULL
                WHERE issuer = ? AND org_id = ?
                """, actor.issuer(), org);

        new RequestRetention(db, clock, "another issuer", Duration.ZERO, false).expire();
        assertThat(db.queryForObject("SELECT count(*) FROM access_requests WHERE org_id = ?", Integer.class, org)).isEqualTo(8);
        new RequestRetention(db, clock, actor.issuer(), Duration.ofDays(90), true).expire();
        for (UUID id : expired) {
            assertThat(db.queryForObject("SELECT count(*) FROM request_history WHERE request_id = ?", Integer.class, id)).isZero();
        }
        assertThat(db.queryForList("SELECT id FROM access_requests WHERE org_id = ?", UUID.class, org))
                .containsExactlyInAnyOrder(pending, approved, recent);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RequestRetention(db, clock, actor.issuer(), Duration.ofDays(30), true))
                .withMessage("Cloud history retention must be 90 days");
        var shorter = new RequestRetention(db, clock, actor.issuer(), Duration.ofDays(30), false);
        shorter.expire();
        shorter.expire();
        assertThat(db.queryForList("SELECT id FROM access_requests WHERE org_id = ?", UUID.class, org))
                .containsExactlyInAnyOrder(pending, approved);
    }

    @Test
    void restoredRequestsStayOutsideTheQueueDetailAndScheduledJobs() throws Exception {
        Instant now = Instant.now().plusSeconds(5);
        UUID pending = datedRequest("Pending", now.minus(Duration.ofDays(100)));
        UUID expired = datedRequest("Closed", now.minus(Duration.ofDays(100)));
        db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ? AND org_id = ?", actor.issuer(), org);
        var due = db.queryForObject("SELECT next_check_at FROM access_requests WHERE id = ?", java.sql.Timestamp.class, pending);
        authorise(actor, ConnectionApi.Role.ADMIN);
        assertThat(requests.queue(actor, org, 1).entries()).isEmpty();
        assertThatThrownBy(() -> requests.detail(actor, pending)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(AccessRequests.Missing.class);

        worker(now).checkDue();
        verify(connections, never()).checkGrant(anyString(), anyString(), anyString());
        assertThat(db.queryForObject("SELECT next_check_at FROM access_requests WHERE id = ?", java.sql.Timestamp.class, pending)).isEqualTo(due);
        new RequestRetention(db, Clock.fixed(now, ZoneOffset.UTC), actor.issuer(), Duration.ZERO, false).expire();
        assertThat(db.queryForList("SELECT id FROM access_requests WHERE org_id = ?", UUID.class, org))
                .containsExactlyInAnyOrder(pending, expired);
    }

    private UUID datedRequest(String state, Instant transitioned) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, reason, state)
                VALUES (?, ?, ?, 'env', ?, 'Payments', 'release notes', ?)
                """, id, actor.issuer(), org, id.toString(), state);
        db.update("INSERT INTO request_history (request_id, state, actor_id, recorded_at) VALUES (?, 'Pending', ?, ?)",
                id, id.toString(), java.sql.Timestamp.from(transitioned.minus(Duration.ofDays(300))));
        if (!state.equals("Pending")) {
            db.update("INSERT INTO request_history (request_id, state, actor_id, recorded_at) VALUES (?, ?, 'fixture', ?)",
                    id, state, java.sql.Timestamp.from(transitioned));
        }
        return id;
    }

    @Test
    void rollsBackTheRequestWhenItsFirstHistoryEntryFails() {
        db.execute("ALTER TABLE request_history ADD CONSTRAINT deny_initial_entry CHECK (false) NOT VALID");
        try {
            assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(DataAccessException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM access_requests WHERE org_id=?", Integer.class, org)).isZero();
        } finally {
            db.execute("ALTER TABLE request_history DROP CONSTRAINT deny_initial_entry");
        }
    }
}
