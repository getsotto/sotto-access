package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.grantreviews.GrantInventoryCollector.EnvironmentInventory;
import uk.co.getsotto.access.grantreviews.GrantReviewCampaigns.Decision;
import uk.co.getsotto.access.grantreviews.GrantReviewCampaigns.VerifiedEvidence;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryGrant;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryObservation;
import uk.co.getsotto.access.sotto.ConnectionApi.Membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.ADMIN;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.OWNER;

class GrantReviewCampaignsPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final OffsetDateTime START = OffsetDateTime.parse("2090-02-02T00:00:00Z");
    private static JdbcTemplate db;
    private static TransactionTemplate transaction;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";
    private final UUID campaign = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final SottoIdentity owner = new SottoIdentity(issuer, "owner");
    private final SottoIdentity admin = new SottoIdentity(issuer, "admin");
    private final OrganisationConnections connections = mock(OrganisationConnections.class);

    @BeforeAll
    static void migrate() {
        PG.start();
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        source.setSchema("access");
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @AfterAll
    static void stop() {
        PG.stop();
    }

    @BeforeEach
    void connect() {
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, 'org', ?, ?, 'test', decode('00','hex'))
                """, issuer, attempt, UUID.randomUUID());
        db.update("""
                INSERT INTO grant_review_campaigns (id, issuer, org_id, active_attempt, scheduled_for, created_at, state)
                VALUES (?, ?, 'org', ?, ?, ?, 'WaitingOwnerAuthorisation')
                """, campaign, issuer, attempt, START, START);
        when(connections.eligibility("org", owner, attempt)).thenReturn(new Eligibility(false, true, false, false));
        when(connections.eligibility("org", admin, attempt)).thenReturn(new Eligibility(false, true, false, false));
        var ownerMembership = mock(Membership.class);
        var adminMembership = mock(Membership.class);
        when(ownerMembership.role()).thenReturn(OWNER);
        when(adminMembership.role()).thenReturn(ADMIN);
        when(connections.requireMember("org", owner)).thenReturn(new Member(issuer, "org", attempt, ownerMembership));
        when(connections.requireMember("org", admin)).thenReturn(new Member(issuer, "org", attempt, adminMembership));
    }

    @Test
    void onlyAnOwnerCanRestartAndReviewFreshEvidence() {
        var service = at(START);
        var original = evidence(Set.of("prod"));
        service.importEvidence(owner, "org", campaign, original);
        var grant = service.page(owner, "org", campaign, 0).grants().getFirst().grantId();
        service.assign(owner, "org", campaign, grant, admin.userId());
        when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId()))
                .thenReturn(new InventoryObservation(true, 3L, 5L));
        assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.KEEP, "Still needed"))
                .isInstanceOf(GrantReviewCampaigns.StaleGrant.class);
        assertThatThrownBy(() -> service.restart(admin, "org", campaign)).isInstanceOf(AccessDeniedException.class);

        service.restart(owner, "org", campaign);
        var waiting = service.page(owner, "org", campaign, 0);
        assertThat(waiting.state()).isEqualTo("WaitingOwnerAuthorisation");
        assertThat(waiting.evidence()).isNull();
        assertThat(waiting.grants()).isEmpty();
        assertThat(service.authorise(owner, "org", campaign).activeAttempt()).isEqualTo(attempt);
        assertThatThrownBy(() -> service.importEvidence(owner, "org", campaign, original))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("before the campaign restarted");
        var restarted = at(START.plusMinutes(1));
        restarted.importEvidence(owner, "org", campaign, evidence(Set.of("prod"), 5L, START.plusMinutes(1)));
        var refreshed = restarted.page(owner, "org", campaign, 0).grants().getFirst().grantId();
        assertThat(refreshed).isNotEqualTo(grant);
        restarted.assign(owner, "org", campaign, refreshed, admin.userId());
        restarted.decide(admin, "org", campaign, refreshed, Decision.KEEP, "Still needed after refresh");
        restarted.complete(owner, "org", campaign);
        assertThat(restarted.page(owner, "org", campaign, 0).state()).isEqualTo("Completed");
    }

    @Test
    void incompleteScopeLeavesNoDurableEvidenceAndCannotBeSignedOff() {
        var service = at(START);
        assertThatThrownBy(() -> service.importEvidence(owner, "org", campaign, evidence(Set.of("prod", "test"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM grant_review_evidence WHERE campaign_id = ?",
                Integer.class, campaign)).isZero();
        assertThatThrownBy(() -> service.complete(owner, "org", campaign)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void assignedIndependentCurrentReviewerCanInvestigateThenRecommendRemoval() {
        var service = at(START);
        assertThatThrownBy(() -> service.importEvidence(admin, "org", campaign, evidence(Set.of("prod"))))
                .isInstanceOf(AccessDeniedException.class);
        service.importEvidence(owner, "org", campaign, evidence(Set.of("prod")));
        var grant = service.page(owner, "org", campaign, 0).grants().getFirst().grantId();
        assertThatThrownBy(() -> service.page(admin, "org", campaign, 0)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.assign(owner, "org", campaign, grant, owner.userId()))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.KEEP, "Still needed"))
                .isInstanceOf(AccessDeniedException.class);
        service.assign(owner, "org", campaign, grant, admin.userId());
        var membership = connections.requireMember("org", admin).scope();
        when(membership.role()).thenReturn(uk.co.getsotto.access.sotto.ConnectionApi.Role.MEMBER);
        assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.KEEP, "Still needed"))
                .isInstanceOf(AccessDeniedException.class);
        when(membership.role()).thenReturn(ADMIN);
        when(connections.eligibility("org", admin, attempt)).thenReturn(new Eligibility(false, false, false, false));
        assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.KEEP, "Still needed"))
                .isInstanceOf(AccessDeniedException.class);
        when(connections.eligibility("org", admin, attempt)).thenReturn(new Eligibility(false, true, false, false));
        assertThat(service.page(admin, "org", campaign, 0).grants()).hasSize(1);
        assertThatThrownBy(() -> service.complete(owner, "org", campaign)).isInstanceOf(IllegalStateException.class);
        when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId()))
                .thenReturn(new InventoryObservation(true, 3L, 4L));
        service.decide(admin, "org", campaign, grant, Decision.INVESTIGATE, "Check ownership");
        assertThatThrownBy(() -> service.complete(owner, "org", campaign)).isInstanceOf(IllegalStateException.class);
        service.decide(admin, "org", campaign, grant, Decision.REMOVE, "Access is obsolete");
        service.complete(owner, "org", campaign);
        at(START.plusDays(90).minusSeconds(1)).expireCompletedEvidence();
        assertThat(db.queryForObject("SELECT count(*) FROM grant_review_decisions WHERE campaign_id = ?",
                Integer.class, campaign)).isEqualTo(2);
        at(START.plusDays(90)).expireCompletedEvidence();
        assertThat(service.page(owner, "org", campaign, 0).grants()).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM grant_review_decisions WHERE campaign_id = ?",
                Integer.class, campaign)).isZero();
        assertThat(db.queryForObject("SELECT generation FROM grant_review_pending_removals WHERE campaign_id = ?",
                Long.class, campaign)).isEqualTo(3L);
        when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId()))
                .thenReturn(new InventoryObservation(true, 4L, 1L));
        var reconciliationTime = START.plusDays(90);
        var reconciler = at(reconciliationTime);
        assertThat(reconciler.confirmRemoval(owner, "org", campaign, grant)).isFalse();
        reconciler.reconcilePendingRemovals();
        assertThat(reconciler.pendingRemovals(owner, "org", campaign)).hasSize(1);

        when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId()))
                .thenThrow(new MetadataUnavailable());
        at(reconciliationTime.plusMinutes(1)).reconcilePendingRemovals();
        assertThat(reconciler.pendingRemovals(owner, "org", campaign)).hasSize(1);

        doReturn(new InventoryObservation(false, null, null))
                .when(connections).grantInventoryObservation("org", attempt, "prod", owner.userId());
        at(reconciliationTime.plusMinutes(1)).reconcilePendingRemovals();
        assertThat(reconciler.pendingRemovals(owner, "org", campaign)).hasSize(1);
        at(reconciliationTime.plusMinutes(2)).reconcilePendingRemovals();
        at(reconciliationTime.plusMinutes(3)).reconcilePendingRemovals();
        assertThat(reconciler.pendingRemovals(owner, "org", campaign)).isEmpty();
        assertThat(reconciler.confirmRemoval(owner, "org", campaign, grant)).isFalse();
    }

    @Test
    void decisionsRequireTheRecordedGenerationAndRevision() {
        var service = at(START);
        service.importEvidence(owner, "org", campaign, evidence(Set.of("prod")));
        var grant = service.page(owner, "org", campaign, 0).grants().getFirst().grantId();
        service.assign(owner, "org", campaign, grant, admin.userId());

        for (var observation : List.of(new InventoryObservation(true, 4L, 4L),
                new InventoryObservation(true, 3L, 5L), new InventoryObservation(false, null, null))) {
            when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId())).thenReturn(observation);
            assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.REMOVE, "Obsolete"))
                    .isInstanceOf(GrantReviewCampaigns.StaleGrant.class).hasMessageContaining("fresh evidence");
        }
        when(connections.grantInventoryObservation("org", attempt, "prod", owner.userId()))
                .thenThrow(new MetadataUnavailable());
        assertThatThrownBy(() -> service.decide(admin, "org", campaign, grant, Decision.KEEP, "Still needed"))
                .isInstanceOf(MetadataUnavailable.class);
        assertThat(service.page(owner, "org", campaign, 0).grants().getFirst().decision()).isNull();
        assertThat(service.pendingRemovals(owner, "org", campaign)).isEmpty();
    }

    private VerifiedEvidence evidence(Set<String> scope) {
        return evidence(scope, 4L, START);
    }

    private VerifiedEvidence evidence(Set<String> scope, long revision, OffsetDateTime finished) {
        return new VerifiedEvidence(issuer, "org", attempt, campaign, owner.userId(), scope,
                finished.minusMinutes(1).toInstant(), finished.toInstant(),
                List.of(new EnvironmentInventory("prod", UUID.randomUUID(), finished.minusSeconds(30).toInstant(),
                        List.of(new InventoryGrant(owner.userId(), 3L, revision)))));
    }

    private GrantReviewCampaigns at(OffsetDateTime time) {
        return new GrantReviewCampaigns(connections, db, transaction, Clock.fixed(time.toInstant(), ZoneOffset.UTC));
    }
}
