package uk.co.getsotto.access.requests;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

class RenewalRetentionPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final Instant NOW = Instant.parse("2090-02-02T00:00:00Z");
    private static final Instant CUTOFF = NOW.minus(Duration.ofDays(90));
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";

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

    @Test
    void scheduledRetentionExpiresTerminalRenewalsAtTheBoundaryAndKeepsOpenAndRestoredRenewals() {
        publish(issuer, "ordinary", false);
        publish(issuer, "restored", true);
        String otherIssuer = issuer + "/other";
        publish(otherIssuer, "ordinary", false);
        var expired = List.of("Declined", "Withdrawn", "Fulfilled", "Superseded", "Closed").stream()
                .map(state -> renewal(issuer, "ordinary", state, CUTOFF)).toList();
        UUID recent = renewal(issuer, "ordinary", "Fulfilled", CUTOFF.plusSeconds(1));
        UUID pending = renewal(issuer, "ordinary", "Pending", CUTOFF.minusSeconds(1));
        UUID approved = renewal(issuer, "ordinary", "Approved", CUTOFF.minusSeconds(1));
        UUID restored = renewal(issuer, "restored", "Closed", CUTOFF);
        UUID foreign = renewal(otherIssuer, "ordinary", "Closed", CUTOFF);

        retention().expire();

        expired.forEach(id -> assertPresent(id, false));
        List.of(recent, pending, approved, restored, foreign).forEach(id -> assertPresent(id, true));
    }

    @Test
    void restoreRetentionExpiresOnlyTerminalRenewalsForTheOrganisationBeingReleased() {
        publish(issuer, "restored", true);
        publish(issuer, "other", true);
        UUID expired = renewal(issuer, "restored", "Superseded", CUTOFF);
        UUID recent = renewal(issuer, "restored", "Closed", CUTOFF.plusSeconds(1));
        UUID approved = renewal(issuer, "restored", "Approved", CUTOFF);
        UUID other = renewal(issuer, "other", "Fulfilled", CUTOFF);

        tx.executeWithoutResult(status -> {
            db.queryForObject("""
                    SELECT 1 FROM organisation_connections WHERE issuer = ? AND org_id = 'restored' FOR UPDATE
                    """, Integer.class, issuer);
            retention().expireRestored("restored");
        });

        assertPresent(expired, false);
        List.of(recent, approved, other).forEach(id -> assertPresent(id, true));
    }

    private RequestRetention retention() {
        return new RequestRetention(db, Clock.fixed(NOW, ZoneOffset.UTC), issuer, Duration.ofDays(90), true);
    }

    private static void publish(String issuer, String org, boolean restored) {
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, restore_check_at)
                VALUES (?, ?, ?)
                """, issuer, org, restored ? Timestamp.from(NOW) : null);
        db.update("""
                INSERT INTO environment_publications (issuer, org_id, env_id, label)
                VALUES (?, ?, 'dev', 'Development')
                """, issuer, org);
    }

    private static UUID renewal(String issuer, String org, String state, Instant eventAt) {
        UUID id = UUID.randomUUID();
        Timestamp opened = Timestamp.from(eventAt.minusSeconds(600));
        db.update("""
                INSERT INTO access_renewal_requests (id, issuer, org_id, env_id, requester_id, grant_generation,
                    deadline_revision, grant_end_at, requested_end_at, opened_at, state)
                VALUES (?, ?, ?, 'dev', ?, 1, 0, ?, ?, ?, ?)
                """, id, issuer, org, id.toString(), Timestamp.from(eventAt.plusSeconds(300)),
                Timestamp.from(eventAt.plusSeconds(600)), opened, state);
        db.update("""
                INSERT INTO renewal_history (renewal_id, state, actor_id, recorded_at) VALUES (?, 'Pending', 'requester', ?)
                """, id, opened);
        if (!"Pending".equals(state)) {
            db.update("""
                    INSERT INTO renewal_history (renewal_id, state, actor_id, recorded_at, approved_end_at)
                    VALUES (?, ?, 'fixture', ?, ?)
                    """, id, state, Timestamp.from(eventAt),
                    "Approved".equals(state) ? Timestamp.from(eventAt.plusSeconds(600)) : null);
        }
        return id;
    }

    private static void assertPresent(UUID id, boolean present) {
        assertThat(db.queryForObject("SELECT EXISTS (SELECT FROM access_renewal_requests WHERE id = ?)", Boolean.class, id))
                .isEqualTo(present);
        assertThat(db.queryForObject("SELECT EXISTS (SELECT FROM renewal_history WHERE renewal_id = ?)", Boolean.class, id))
                .isEqualTo(present);
    }
}
