package uk.co.getsotto.access.requests;

import java.time.Instant;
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

        assertThat(renewals.detail(requester, id).state()).isEqualTo("Superseded");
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
        assertThat(renewals.detail(requester, id).state()).isEqualTo("Superseded");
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
