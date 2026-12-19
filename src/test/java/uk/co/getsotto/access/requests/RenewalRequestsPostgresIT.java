package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.DeadlineCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineObservation;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.Membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static uk.co.getsotto.access.requests.AccessRequests.Action.*;
import static uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus.SCHEDULED;
import static uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus.UNAVAILABLE;
import static uk.co.getsotto.access.sotto.ConnectionApi.ReviewerThreshold.*;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.ADMIN;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.MEMBER;

class RenewalRequestsPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final Instant CURRENT = Instant.parse("2090-02-02T00:00:00Z");
    private static final Instant EXTENDED = CURRENT.plusSeconds(600);
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";
    private final UUID attempt = UUID.randomUUID();
    private final SottoIdentity requester = new SottoIdentity(issuer, "requester");
    private final SottoIdentity reviewer = new SottoIdentity(issuer, "reviewer");
    private final OrganisationConnections connections = mock(OrganisationConnections.class);
    private RenewalRequests renewals;

    @BeforeAll
    static void migrate() {
        PG.start();
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        source.setSchema("access");
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @AfterAll
    static void stop() { PG.stop(); }

    @BeforeEach
    void connect() {
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, 'org', ?, ?, 'test', decode('00','hex'))
                """, issuer, attempt, UUID.randomUUID());
        db.update("""
                INSERT INTO environment_publications (issuer, org_id, env_id, label)
                VALUES (?, 'org', 'dev', 'Development')
                """, issuer);
        var member = mock(Membership.class);
        var admin = mock(Membership.class);
        when(member.role()).thenReturn(MEMBER);
        when(admin.role()).thenReturn(ADMIN);
        when(connections.requireMember("org", requester)).thenReturn(new Member(issuer, "org", attempt, member));
        when(connections.requireMember("org", reviewer)).thenReturn(new Member(issuer, "org", attempt, admin));
        renewals = new RenewalRequests(db, tx, connections, issuer);
        observe(42L, 0L, CURRENT);
    }

    @Test
    void retriesAnExistingVoteAfterAnOutageAndRechecksAllMatchingVoters() {
        var second = additionalReviewer("second");
        UUID id = submitWithTwoReviewers();
        var candidates = List.of("reviewer", "second");
        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 2, candidates))
                .thenReturn(TEMPORARILY_UNKNOWN, INSUFFICIENT, SUFFICIENT);

        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        assertThatThrownBy(() -> renewals.act(second, id, APPROVE, EXTENDED.plusNanos(999)))
                .isInstanceOf(RenewalRequests.ApprovalCheckUnavailable.class);
        assertThat(renewals.detail(requester, id).votes()).hasSize(2);

        assertThat(renewals.act(second, id, APPROVE, EXTENDED.plusSeconds(60))).isTrue();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Pending");
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Approved");
        assertThat(detail.approvedEnd()).isEqualTo(EXTENDED);
        assertThat(detail.votes()).extracting(RenewalRequests.Vote::end).containsExactly(EXTENDED, EXTENDED);
    }

    @Test
    void differentDeadlinesStayPendingAndOneDeclinePreservesVotes() {
        var second = additionalReviewer("second");
        UUID id = submitWithTwoReviewers();

        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        assertThat(renewals.act(second, id, APPROVE, EXTENDED.plusSeconds(60))).isTrue();
        verify(connections, never()).reviewerThreshold(anyString(), any(), anyString(), anyString(), anyInt(), anyList());
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Pending");

        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, List.of("reviewer")))
                .thenReturn(INSUFFICIENT, SUFFICIENT);
        assertThatThrownBy(() -> renewals.act(reviewer, id, DECLINE, null))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(renewals.act(reviewer, id, DECLINE, null)).isTrue();
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Declined");
        assertThat(detail.votes()).extracting(RenewalRequests.Vote::end)
                .containsExactly(EXTENDED, EXTENDED.plusSeconds(60));
    }

    @Test
    void fullVoteSetRejectsNewVotersAndAllowsExistingVotersToRetry() {
        var newcomer = additionalReviewer("newcomer");
        UUID id = submitWithTwoReviewers();
        db.update("""
                INSERT INTO renewal_reviewer_votes (renewal_id, reviewer_id, approved_at, approved_end_at)
                SELECT ?, CASE WHEN n = 1 THEN 'reviewer' ELSE 'reviewer-' || n END, now(), ?::timestamptz
                FROM generate_series(1, 50) n
                """, id, EXTENDED.toString());
        when(connections.reviewerThreshold(eq("org"), eq(attempt), eq("dev"), eq("requester"), eq(2), anyList()))
                .thenAnswer(call -> {
                    assertThat(call.<List<String>>getArgument(5)).hasSize(50);
                    return SUFFICIENT;
                });

        assertThatThrownBy(() -> renewals.act(newcomer, id, APPROVE, EXTENDED))
                .isInstanceOf(RenewalRequests.Invalid.class).hasMessageContaining("vote limit");
        assertThat(renewals.detail(requester, id).voteLimitReached()).isTrue();
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");
    }

    @Test
    void thresholdOneGroupGatesIntakeAndReviewWhilePreservingRequesterHistory() {
        var group = reviewerGroup(1, "reviewer");
        var outsider = additionalReviewer("outsider");
        var candidates = List.of("reviewer");
        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, candidates))
                .thenReturn(INSUFFICIENT);
        assertThat(renewals.inspect(requester, "org", "dev").canSubmit()).isFalse();
        assertThatThrownBy(() -> renewals.submit(requester, "org", "dev", EXTENDED))
                .isInstanceOf(RenewalRequests.Invalid.class);

        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, candidates))
                .thenReturn(SUFFICIENT);
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        assertThat(renewals.queue(reviewer, "org", 1).entries()).extracting(RenewalRequests.Entry::id).containsExactly(id);
        assertThat(renewals.queue(outsider, "org", 1).entries()).isEmpty();
        assertThatThrownBy(() -> renewals.detail(outsider, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> renewals.act(outsider, id, DECLINE, null)).isInstanceOf(AccessRequests.Missing.class);

        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, candidates))
                .thenReturn(SUFFICIENT)
                .thenAnswer(call -> {
                    db.update("DELETE FROM reviewer_group_members WHERE issuer = ? AND group_id = ?", issuer, group);
                    return SUFFICIENT;
                });
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        assertThatThrownBy(() -> renewals.act(reviewer, id, APPROVE, EXTENDED)).isInstanceOf(AccessRequests.Missing.class);
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Pending");
        assertThat(detail.votes()).extracting(RenewalRequests.Vote::reviewer).containsExactly("reviewer");
        assertThat(renewals.act(requester, id, WITHDRAW, null)).isTrue();
    }

    @Test
    void removedGroupVotersCannotContributeToMatchingQuorum() {
        var second = additionalReviewer("second");
        var third = additionalReviewer("third");
        var group = reviewerGroup(2, "reviewer", "second", "third");
        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 2, List.of("reviewer", "second", "third")))
                .thenReturn(SUFFICIENT);
        for (var candidate : List.of("reviewer", "second", "third")) {
            when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, List.of(candidate)))
                    .thenReturn(SUFFICIENT);
        }
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        db.update("DELETE FROM reviewer_group_members WHERE issuer = ? AND group_id = ? AND user_id = 'reviewer'", issuer, group);
        assertThat(renewals.act(second, id, APPROVE, EXTENDED)).isTrue();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Pending");
        verify(connections, never()).reviewerThreshold("org", attempt, "dev", "requester", 2, List.of("reviewer", "second"));

        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 2, List.of("second", "third")))
                .thenReturn(SUFFICIENT);
        assertThat(renewals.act(third, id, APPROVE, EXTENDED)).isTrue();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");
    }

    @Test
    void replacementGroupReviewerCanApproveAfterFiftyDepartedVoters() {
        var group = reviewerGroup(1, "reviewer");
        var replacement = additionalReviewer("replacement");
        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, List.of("reviewer")))
                .thenReturn(SUFFICIENT);
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        db.update("""
                INSERT INTO renewal_reviewer_votes (renewal_id, reviewer_id, approved_at, approved_end_at)
                SELECT ?, 'departed-' || n, now(), ?::timestamptz FROM generate_series(1, 50) n
                """, id, EXTENDED.toString());
        db.update("UPDATE reviewer_group_members SET user_id = 'replacement' WHERE issuer = ? AND group_id = ?",
                issuer, group);
        when(connections.reviewerThreshold("org", attempt, "dev", "requester", 1, List.of("replacement")))
                .thenReturn(SUFFICIENT);

        assertThat(renewals.detail(replacement, id).voteLimitReached()).isFalse();
        assertThatThrownBy(() -> renewals.detail(reviewer, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThat(renewals.act(replacement, id, APPROVE, EXTENDED)).isTrue();
        var detail = renewals.detail(reviewer, id);
        assertThat(detail.state()).isEqualTo("Approved");
        assertThat(detail.approvedEnd()).isEqualTo(EXTENDED);
        assertThat(detail.generation()).isEqualTo(42L);
        assertThat(detail.canReview()).isFalse();
        assertThat(detail.votes()).hasSize(51);
    }

    private UUID reviewerGroup(int threshold, String... members) {
        UUID group = UUID.randomUUID();
        db.update("INSERT INTO reviewer_groups (issuer, org_id, group_id, label) VALUES (?, 'org', ?, 'Reviewers')", issuer, group);
        for (var member : members) {
            db.update("INSERT INTO reviewer_group_members (issuer, org_id, group_id, user_id) VALUES (?, 'org', ?, ?)",
                    issuer, group, member);
        }
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id, reviewer_threshold, reviewer_group_id)
                VALUES (?, 'org', 'dev', 1, 'reviewer', ?, ?)
                """, issuer, threshold, group);
        return group;
    }

    private UUID submitWithTwoReviewers() {
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id, reviewer_threshold)
                VALUES (?, 'org', 'dev', 1, 'reviewer', 2)
                """, issuer);
        return renewals.submit(requester, "org", "dev", EXTENDED);
    }

    private SottoIdentity additionalReviewer(String id) {
        var actor = new SottoIdentity(issuer, id);
        var admin = mock(Membership.class);
        when(admin.role()).thenReturn(ADMIN);
        when(connections.requireMember("org", actor)).thenReturn(new Member(issuer, "org", attempt, admin));
        return actor;
    }

    @Test
    void submissionRejectsAStaleGenerationOrRevision() {
        observe(43L, 1L, CURRENT);

        assertThatThrownBy(() -> renewals.submit(requester, "org", "dev", EXTENDED, 42L, 1L))
                .isInstanceOf(RenewalRequests.Invalid.class);
        assertThatThrownBy(() -> renewals.submit(requester, "org", "dev", EXTENDED, 43L, 0L))
                .isInstanceOf(RenewalRequests.Invalid.class);
        assertThat(renewals.inspect(requester, "org", "dev").openId()).isNull();

        UUID id = renewals.submit(requester, "org", "dev", EXTENDED, 43L, 1L);
        assertThat(renewals.detail(requester, id).generation()).isEqualTo(43L);
        assertThat(renewals.detail(requester, id).revision()).isEqualTo(1L);
    }

    @Test
    void reportsTheGrantChangeWhenBothGrantAndPolicyAreStale() {
        observe(43L, 1L, CURRENT);
        db.update("""
                INSERT INTO environment_review_policies (issuer, org_id, env_id, version, review_instructions, author_id)
                VALUES (?, 'org', 'dev', 1, 'Confirm the change window.', 'reviewer')
                """, issuer);

        assertThatThrownBy(() -> renewals.submit(requester, "org", "dev", EXTENDED, 42L, 0L, 0L))
                .isInstanceOf(RenewalRequests.Invalid.class)
                .hasMessageContaining("The temporary grant changed");
        assertThatThrownBy(() -> renewals.submit(requester, "org", "dev", EXTENDED, 43L, 1L, 0L))
                .isInstanceOf(RequestReviewPolicy.Changed.class);
        assertThat(renewals.inspect(requester, "org", "dev").openId()).isNull();
    }

    @Test
    void comparesObservedDeadlinesAtStoragePrecisionAndKeepsTerminalEvidence() {
        observe(42L, 0L, CURRENT.plusNanos(999));
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED, 42L, 0L);
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();

        observe(42L, 1L, EXTENDED.plusNanos(999));
        renewals.reconcile();
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Fulfilled");
        assertThat(detail.observedStatus()).isEqualTo("scheduled");
        assertThat(detail.observedGeneration()).isEqualTo(42L);
        assertThat(detail.observedRevision()).isEqualTo(1L);
        assertThat(detail.observedEnd()).isEqualTo(EXTENDED);
        assertThat(detail.approvalElapsed()).isFalse();
    }

    @Test
    void detailReportsAnElapsedApprovalUsingDatabaseTime() {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        db.update("UPDATE access_renewal_requests SET state = 'Approved' WHERE id = ?", id);
        db.update("""
                INSERT INTO renewal_history (renewal_id, state, actor_id, recorded_at, approved_end_at)
                SELECT ?, 'Approved', 'reviewer', now() - interval '2 minutes', now() - interval '1 minute'
                """, id);

        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Approved");
        assertThat(detail.approvedEnd()).isNotNull();
        assertThat(detail.approvalElapsed()).isTrue();
        assertThat(detail.observedStatus()).isNull();
    }

    @Test
    void closesOnlyOnConfirmedExtensionAndAllowsTheNextRenewal() {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        assertThat(renewals.submit(requester, "org", "dev", EXTENDED.plusSeconds(60))).isEqualTo(id);
        assertThat(renewals.detail(requester, id).requestedEnd()).isEqualTo(EXTENDED);
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();

        renewals.reconcile();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");
        observe(42L, 1L, EXTENDED);
        renewals.reconcile();
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Fulfilled");
        assertThat(detail.approvedEnd()).isEqualTo(EXTENDED);
        assertThat(detail.history()).extracting(RenewalRequests.Event::state).containsExactly("Pending", "Approved", "Fulfilled");
        assertThat(renewals.submit(requester, "org", "dev", EXTENDED.plusSeconds(60))).isNotEqualTo(id);
    }

    @Test
    void declineMakesNoUpstreamGrantCall() {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        clearInvocations(connections);

        assertThat(renewals.act(reviewer, id, DECLINE, null)).isTrue();

        verify(connections, never()).checkGrantDeadline(anyString(), anyString(), anyString(), any());
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Declined");
    }

    @Test
    void replacementWithTheApprovedDeadlineSupersedesRatherThanFulfilling() {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        when(connections.checkGrantDeadline("org", "dev", "requester", null))
                .thenReturn(new DeadlineCheck(attempt, new DeadlineObservation(UNAVAILABLE, null)));
        when(connections.checkGrant("org", "dev", "requester")).thenReturn(new GrantCheck(attempt, GrantStatus.GRANTED));
        renewals.reconcile();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");

        observe(43L, 1L, EXTENDED);
        renewals.reconcile();

        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Superseded");
        assertThat(detail.observedStatus()).isEqualTo("scheduled");
        assertThat(detail.observedGeneration()).isEqualTo(43L);
        assertThat(detail.observedRevision()).isEqualTo(1L);
        assertThat(detail.observedEnd()).isEqualTo(EXTENDED);
    }

    @ParameterizedTest
    @EnumSource(value = GrantStatus.class, names = {"ABSENT", "REQUESTER_LEFT"})
    void unavailableDeadlineSupersedesOnlyAfterTheSameConnectionConfirmsRevocation(GrantStatus status) {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        assertThat(renewals.act(reviewer, id, APPROVE, EXTENDED)).isTrue();
        when(connections.checkGrantDeadline("org", "dev", "requester", null))
                .thenReturn(new DeadlineCheck(attempt, new DeadlineObservation(UNAVAILABLE, null)));
        when(connections.checkGrant("org", "dev", "requester"))
                .thenThrow(new OrganisationConnections.MetadataUnavailable())
                .thenReturn(new GrantCheck(UUID.randomUUID(), status), new GrantCheck(attempt, status));

        renewals.reconcile();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");
        renewals.reconcile();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Approved");
        renewals.reconcile();
        var detail = renewals.detail(requester, id);
        assertThat(detail.state()).isEqualTo("Superseded");
        assertThat(detail.observedStatus()).isEqualTo(status == GrantStatus.ABSENT ? "absent" : "requester_left");
        assertThat(detail.observedGeneration()).isNull();
        assertThat(detail.observedRevision()).isNull();
        assertThat(detail.observedEnd()).isNull();
    }

    @Test
    void approvalRequiresTheOriginalDeadlineRevision() {
        UUID id = renewals.submit(requester, "org", "dev", EXTENDED);
        observe(42L, 1L, CURRENT);

        assertThatThrownBy(() -> renewals.act(reviewer, id, APPROVE, EXTENDED))
                .isInstanceOf(RenewalRequests.Invalid.class);
        renewals.reconcile();
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Superseded");
    }

    private void observe(long generation, long revision, Instant end) {
        when(connections.checkGrantDeadline("org", "dev", "requester", null))
                .thenReturn(new DeadlineCheck(attempt, new DeadlineObservation(SCHEDULED, generation, end, true, revision)));
    }
}
