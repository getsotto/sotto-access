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
import uk.co.getsotto.access.organisations.OrganisationConnections.DeadlineCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.grantreviews.GrantInventoryCollector.EnvironmentInventory;
import uk.co.getsotto.access.grantreviews.GrantReviewCampaigns.Decision;
import uk.co.getsotto.access.grantreviews.GrantReviewCampaigns.VerifiedEvidence;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineObservation;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.InventoryGrant;
import uk.co.getsotto.access.sotto.ConnectionApi.Membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
        when(connections.checkGrantDeadline("org", "prod", owner.userId(), 3L)).thenReturn(
                new DeadlineCheck(attempt, new DeadlineObservation(DeadlineStatus.REMOVED, 4L, START.toInstant(), true)));
        assertThat(service.confirmRemoval(owner, "org", campaign, grant)).isFalse();
        when(connections.checkGrantDeadline("org", "prod", owner.userId(), 3L)).thenReturn(
                new DeadlineCheck(attempt, new DeadlineObservation(DeadlineStatus.REMOVED, 3L, START.toInstant(), true)));
        when(connections.checkGrant("org", "prod", owner.userId())).thenReturn(new GrantCheck(attempt, GrantStatus.GRANTED));
        assertThat(service.confirmRemoval(owner, "org", campaign, grant)).isFalse();
        when(connections.checkGrant("org", "prod", owner.userId())).thenReturn(new GrantCheck(attempt, GrantStatus.ABSENT));
        assertThat(service.confirmRemoval(owner, "org", campaign, grant)).isTrue();
        assertThat(service.confirmRemoval(owner, "org", campaign, grant)).isFalse();
    }

    private VerifiedEvidence evidence(Set<String> scope) {
        return new VerifiedEvidence(issuer, "org", attempt, campaign, owner.userId(), scope,
                START.minusMinutes(1).toInstant(), START.toInstant(),
                List.of(new EnvironmentInventory("prod", UUID.randomUUID(), START.minusSeconds(30).toInstant(),
                        List.of(new InventoryGrant(owner.userId(), 3L, 4L)))));
    }

    private GrantReviewCampaigns at(OffsetDateTime time) {
        return new GrantReviewCampaigns(connections, db, transaction, Clock.fixed(time.toInstant(), ZoneOffset.UTC));
    }
}
