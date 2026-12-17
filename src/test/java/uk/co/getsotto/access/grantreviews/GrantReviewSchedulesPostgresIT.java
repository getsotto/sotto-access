package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
import uk.co.getsotto.access.sotto.ConnectionApi.Membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.ADMIN;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.OWNER;

class GrantReviewSchedulesPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final OffsetDateTime START = OffsetDateTime.parse("2090-02-02T00:00:00Z");
    private static JdbcTemplate db;
    private static TransactionTemplate transaction;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";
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
        var ownerMembership = mock(Membership.class);
        var adminMembership = mock(Membership.class);
        when(ownerMembership.role()).thenReturn(OWNER);
        when(adminMembership.role()).thenReturn(ADMIN);
        when(connections.requireMember("org", owner)).thenReturn(new Member(issuer, "org", attempt, ownerMembership));
        when(connections.requireMember("org", admin)).thenReturn(new Member(issuer, "org", attempt, adminMembership));
    }

    @Test
    void onlyAnOwnerOfTheCurrentConnectionCanReadOrConfigureTheSchedule() {
        var service = at(START);
        assertThatThrownBy(() -> service.page(admin, "org")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.configure(admin, "org", attempt, 7, true))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.configure(owner, "org", UUID.randomUUID(), 7, true))
                .isInstanceOf(MetadataUnavailable.class);
        assertThatThrownBy(() -> service.configure(owner, "org", attempt, 0, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.page(owner, "org").schedule()).isNull();
        service.configure(owner, "org", attempt, 7, true);
        at(START.plusDays(2)).configure(owner, "org", attempt, 7, true);
        assertThat(service.page(owner, "org").schedule().nextDueAt()).isEqualTo(START.plusDays(7));
    }

    @Test
    void createsOnlyOneWaitingCampaignPerSlotAndResumesCadenceAfterDowntime() {
        var service = at(START);
        service.configure(owner, "org", attempt, 7, true);
        service.createDueCampaigns();
        assertThat(service.page(owner, "org").waitingCampaigns()).isEmpty();

        var due = at(START.plusDays(16));
        due.createDueCampaigns();
        var page = due.page(owner, "org");
        assertThat(page.waitingCampaigns()).singleElement()
                .extracting(GrantReviewSchedules.Campaign::scheduledFor).isEqualTo(START.plusDays(7));
        assertThat(page.schedule().nextDueAt()).isEqualTo(START.plusDays(21));

        db.update("UPDATE grant_review_schedules SET next_due_at = ? WHERE issuer = ?", START.plusDays(7), issuer);
        due.createDueCampaigns();
        assertThat(due.page(owner, "org")).isEqualTo(page);

        due.configure(owner, "org", attempt, 7, false);
        at(START.plusDays(40)).createDueCampaigns();
        assertThat(due.page(owner, "org").waitingCampaigns()).isEqualTo(page.waitingCampaigns());
    }

    @Test
    void olderCampaignsRemainReachableAfterTheFirstPageFills() {
        var service = at(START);
        service.configure(owner, "org", attempt, 1, true);
        for (int day = 1; day <= 21; day++) {
            at(START.plusDays(day)).createDueCampaigns();
        }

        var newest = service.page(owner, "org");
        assertThat(newest.campaigns()).hasSize(20);
        assertThat(newest.campaigns().getFirst().scheduledFor()).isEqualTo(START.plusDays(21));
        assertThat(newest.campaigns().getLast().scheduledFor()).isEqualTo(START.plusDays(2));
        assertThat(newest.hasOlder()).isTrue();

        var older = service.page(owner, "org", 2);
        assertThat(older.campaigns()).singleElement()
                .extracting(GrantReviewSchedules.Campaign::scheduledFor).isEqualTo(START.plusDays(1));
        assertThat(older.hasOlder()).isFalse();
        assertThat(service.page(owner, "org", 3).campaigns()).isEmpty();
    }

    @Test
    void replacementConnectionDoesNotInheritAnEnabledSchedule() {
        at(START).configure(owner, "org", attempt, 7, true);
        db.update("UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ?", UUID.randomUUID(), issuer);
        at(START.plusDays(7)).createDueCampaigns();
        assertThat(db.queryForObject("SELECT count(*) FROM grant_review_campaigns WHERE issuer = ?", Long.class, issuer))
                .isZero();
    }

    private GrantReviewSchedules at(OffsetDateTime time) {
        return new GrantReviewSchedules(connections, db, transaction, Clock.fixed(time.toInstant(), ZoneOffset.UTC), issuer);
    }
}
