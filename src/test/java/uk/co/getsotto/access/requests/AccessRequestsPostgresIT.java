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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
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
        requests.act(reviewer, id, APPROVE);

        when(connections.eligibility(org, actor, attempt)).thenReturn(export);
        when(connections.eligibility(org, reviewer, attempt)).thenReturn(export);
        assertThat(requests.inspect(actor, org, "env").canSubmit()).isFalse();
        assertThatThrownBy(() -> requests.submit(actor, org, "env", "retry"))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThat(requests.detail(actor, id).canWithdraw()).isTrue();
        assertThat(requests.queue(reviewer, org, 1).reviewAllowed()).isFalse();
        assertThatThrownBy(() -> requests.act(reviewer, id, DECLINE))
                .isInstanceOf(AccessRequests.EligibilityDenied.class);
        requests.act(actor, id, WITHDRAW);
        assertThat(requests.detail(actor, id).history()).extracting(AccessRequests.Event::state)
                .containsExactly("Pending", "Approved", "Withdrawn");

        when(connections.eligibility(org, actor, attempt)).thenReturn(expired);
        assertThatThrownBy(() -> requests.inspect(actor, org, "env")).isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThatThrownBy(() -> requests.detail(actor, id)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        assertThatThrownBy(() -> requests.act(actor, id, WITHDRAW)).isInstanceOf(AccessRequests.EligibilityDenied.class);
        when(connections.eligibility(org, reviewer, attempt)).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThatThrownBy(() -> requests.detail(reviewer, id)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThatThrownBy(() -> requests.queue(reviewer, org, 1)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, APPROVE)).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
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
    void acceptsReasonWithExactly500CharactersIncludingLineBreak() throws Exception {
        // Test case from issue: 498 ASCII chars + CRLF + 1 char = 500 code points
        String reason = "a".repeat(498) + "\r\n" + "b";
        assertThat(reason.codePointCount(0, reason.length())).isEqualTo(501); // Browser submits as 501
        assertThat(reason.replace("\r\n", "\n").codePointCount(0, reason.replace("\r\n", "\n").length())).isEqualTo(500); // Normalized to 500
        
        // Should be accepted after normalization
        var result = requests.submit(actor, org, "env", reason);
        assertThat(result.problem()).isNull();
        assertThat(result.open()).isNotNull();
        
        // Verify line break is preserved in storage
        var detail = requests.detail(actor, result.open().id());
        assertThat(detail.request().reason()).isEqualTo(reason);
    }

    @Test
    void rejectsReasonWith501CharactersIncludingLineBreak() throws Exception {
        // Test case: 499 ASCII chars + CRLF + 1 char = 501 code points
        String reason = "a".repeat(499) + "\r\n" + "b";
        assertThat(reason.codePointCount(0, reason.length())).isEqualTo(502); // Browser submits as 502
        assertThat(reason.replace("\r\n", "\n").codePointCount(0, reason.replace("\r\n", "\n").length())).isEqualTo(501); // Normalized to 501
        
        // Should be rejected
        var result = requests.submit(actor, org, "env", reason);
        assertThat(result.problem()).isEqualTo("Use up to 500 characters of plain text for the reason.");
        assertThat(result.open()).isNull();
    }

    @Test
    void acceptsReasonWithExactly500CharactersIncludingLF() throws Exception {
        // Test case: 499 ASCII chars + LF + 1 char = 500 code points
        String reason = "a".repeat(499) + "\n" + "b";
        assertThat(reason.codePointCount(0, reason.length())).isEqualTo(500);
        
        // Should be accepted
        var result = requests.submit(actor, org, "env", reason);
        assertThat(result.problem()).isNull();
        assertThat(result.open()).isNotNull();
        
        // Verify line break is preserved in storage
        var detail = requests.detail(actor, result.open().id());
        assertThat(detail.request().reason()).isEqualTo(reason);
    }

    @Test
    void preservesEmojiCountWithLineBreaks() throws Exception {
        // Test case with emoji and line break (similar to existing test)
        String reason = "a".repeat(498) + "\r\n" + "😊";
        // The emoji is 2 code points, but after normalization: 498 + 1 (for CRLF->LF) + 2 = 501
        assertThat(reason.codePointCount(0, reason.length())).isEqualTo(501);
        assertThat(reason.replace("\r\n", "\n").codePointCount(0, reason.replace("\r\n", "\n").length())).isEqualTo(500);
        
        // Should be accepted after normalization
        var result = requests.submit(actor, org, "env", reason);
        assertThat(result.problem()).isNull();
        assertThat(result.open()).isNotNull();
        
        // Verify content is preserved
        var detail = requests.detail(actor, result.open().id());
        assertThat(detail.request().reason()).isEqualTo(reason);
    }

    @Test
    void rejectsReasonWith501CharactersIncludingEmojiAndLineBreak() throws Exception {
        // Test case: 499 ASCII chars + CRLF + 1 emoji = 502 code points
        String reason = "a".repeat(499) + "\r\n" + "😊";
        // The emoji is 2 code points, but after normalization: 499 + 1 (for CRLF->LF) + 2 = 502
        assertThat(reason.codePointCount(0, reason.length())).isEqualTo(502);
        assertThat(reason.replace("\r\n", "\n").codePointCount(0, reason.replace("\r\n", "\n").length())).isEqualTo(501);
        
        // Should be rejected
        var result = requests.submit(actor, org, "env", reason);
        assertThat(result.problem()).isEqualTo("Use up to 500 characters of plain text for the reason.");
        assertThat(result.open()).isNull();
    }r.class, org)).isZero();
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
    void onlyAnotherReviewerCanDecideAndOnlyTheRequesterCanWithdraw() throws Exception {
        UUID id = requests.submit(actor, org, "env", "deploy").open().id();
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        var scope = authorise(reviewer, ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> requests.queue(reviewer, org, 1)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, APPROVE)).isInstanceOf(AccessRequests.Missing.class);
        when(scope.role()).thenReturn(ConnectionApi.Role.ADMIN);
        authorise(actor, ConnectionApi.Role.OWNER);
        assertThat(requests.queue(actor, org, 1).entries()).isEmpty();
        assertThat(requests.queue(reviewer, org, 1).entries()).extracting(AccessRequests.QueueEntry::id).containsExactly(id);
        assertThatThrownBy(() -> requests.act(actor, id, DECLINE)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> requests.act(reviewer, id, WITHDRAW)).isInstanceOf(AccessDeniedException.class);

        ready(true, false, false);
        assertThat(requests.detail(actor, id).needsReviewer()).isTrue();
        ready(true, false, true);
        requests.act(reviewer, id, APPROVE);
        requests.act(reviewer, id, DECLINE);
        var approved = requests.detail(actor, id);
        assertThat(approved.request().state()).isEqualTo("Approved");
        assertThat(approved.canWithdraw()).isTrue();
        assertThat(requests.queue(reviewer, org, 1).entries()).isEmpty();
        assertThat(requests.act(actor, id, WITHDRAW)).isTrue();
        assertThat(requests.act(actor, id, WITHDRAW)).isFalse();
        var withdrawn = requests.detail(reviewer, id);
        assertThat(withdrawn.request().state()).isEqualTo("Withdrawn");
        assertThat(withdrawn.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved", "Withdrawn");
        assertThat(withdrawn.history()).extracting(AccessRequests.Event::actor).containsExactly("alice", "reviewer", "alice");
    }

    @Test
    void queueShowsTheOldestPendingRequestsFirstAcrossPages() {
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
    }

    @Test
    void requesterCanWithdrawWhenOnlyReviewerAvailabilityIsUnavailable() {
        UUID id = requests.submit(actor, org, "env", null).open().id();
        when(connections.readiness(org, actor, "env")).thenThrow(new OrganisationConnections.MetadataUnavailable());
        assertThat(requests.detail(actor, id).canWithdraw()).isTrue();
        when(connections.requireMember(org, actor)).thenThrow(new AccessDeniedException("membership removed"));
        assertThatThrownBy(() -> requests.detail(actor, id)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> requests.act(actor, id, WITHDRAW)).isInstanceOf(AccessRequests.Missing.class);
    }

    @Test
    void competingReviewsAndWithdrawalsSerialiseOnTheRequest() throws Exception {
        var reviewer = new SottoIdentity(actor.issuer(), "reviewer");
        authorise(reviewer, ConnectionApi.Role.ADMIN);
        UUID first = requests.submit(actor, org, "env", null).open().id();
        var reviews = race(first, () -> requests.act(reviewer, first, APPROVE), () -> requests.act(reviewer, first, DECLINE));
        assertThat(reviews).containsExactlyInAnyOrder(true, false);
        var decided = requests.detail(actor, first);
        assertThat(decided.request().state()).isIn("Approved", "Declined");
        assertThat(decided.history()).extracting(AccessRequests.Event::state).containsExactly("Pending", decided.request().state());
        requests.act(actor, first, WITHDRAW);

        UUID second = requests.submit(actor, org, "env", null).open().id();
        race(second, () -> requests.act(reviewer, second, APPROVE), () -> requests.act(actor, second, WITHDRAW));
        var withdrawn = requests.detail(actor, second);
        assertThat(withdrawn.request().state()).isEqualTo("Withdrawn");
        assertThat(withdrawn.history().stream().map(AccessRequests.Event::state).toList()).isIn(
                List.of("Pending", "Withdrawn"), List.of("Pending", "Approved", "Withdrawn"));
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
    void unpublicationClosesOnlyOpenRequestsAndPreservesTheirHistory() throws Failure {
        var manager = new SottoIdentity(actor.issuer(), "manager");
        var role = publicationManager(manager, ConnectionApi.Role.ADMIN);
        UUID declined = requests.submit(actor, org, "env", null).open().id();
        requests.act(manager, declined, DECLINE);
        UUID approved = requests.submit(actor, org, "env", "release").open().id();
        requests.act(manager, approved, APPROVE);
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

        var preview = publication.preview(manager, org, "env");
        assertThat(preview.pending()).isOne();
        assertThat(preview.approved()).isOne();

        when(role.role()).thenReturn(ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> publication.preview(manager, org, "env")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> publication.confirm(manager, org, "env", preview.version())).isInstanceOf(AccessDeniedException.class);
        when(role.role()).thenReturn(ConnectionApi.Role.OWNER);
        publication.confirm(manager, org, "env", preview.version());
        publication.confirm(manager, org, "env", preview.version());
        assertThatThrownBy(() -> requests.submit(actor, org, "env", null)).isInstanceOf(AccessRequests.Missing.class);
        assertThatThrownBy(() -> publication.preview(manager, org, "env")).isInstanceOf(AccessRequests.Missing.class);
        assertThat(requests.detail(actor, otherTeam).request().state()).isEqualTo("Pending");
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
            requests.act(reviewer, approved, APPROVE);
            return granted;
        });
        Instant now = Instant.now().plusSeconds(10);
        worker(now).checkDue();
        var history = requests.detail(actor, approved).history();
        assertThat(history).extracting(AccessRequests.Event::state).containsExactly("Pending", "Approved", "Fulfilled");
        assertThat(history.get(1).actor()).isEqualTo("reviewer");
        assertThat(history.getLast().actor()).isNull();

        UUID withdrawn = requests.submit(actor, org, "env", null).open().id();
        doAnswer(call -> {
            requests.act(actor, withdrawn, WITHDRAW);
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
