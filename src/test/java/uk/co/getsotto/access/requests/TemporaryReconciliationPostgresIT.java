package uk.co.getsotto.access.requests;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.DeadlineCheck;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineObservation;
import uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static uk.co.getsotto.access.sotto.ConnectionApi.DeadlineStatus.*;

class TemporaryReconciliationPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final Instant NOW = Instant.parse("2090-02-02T00:00:00Z");
    private static final Instant END = NOW.plusSeconds(600);
    private static JdbcTemplate db;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";
    private final UUID attempt = UUID.randomUUID();
    private final UUID request = UUID.randomUUID();
    private final OrganisationConnections connections = mock(OrganisationConnections.class);

    @BeforeAll
    static void migrate() {
        PG.start();
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        source.setSchema("access");
        db = new JdbcTemplate(source);
    }

    @AfterAll
    static void stop() { PG.stop(); }

    @BeforeEach
    void approve() {
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, 'org', ?, ?, 'test', decode('00','hex'))
                """, issuer, attempt, UUID.randomUUID());
        db.update("""
                INSERT INTO environment_publications (issuer, org_id, env_id, label)
                VALUES (?, 'org', 'dev', 'Development')
                """, issuer);
        db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, state, next_check_at)
                VALUES (?, ?, 'org', 'dev', 'alice', 'Development', 'Approved', ?)
                """, request, issuer, Timestamp.from(NOW));
        db.update("""
                INSERT INTO request_history (request_id, state, actor_id, recorded_at, approved_end_at)
                VALUES (?, 'Approved', 'reviewer', ?, ?)
                """, request, Timestamp.from(NOW.minusSeconds(1)), Timestamp.from(END));
    }

    @Test
    void pinsOnlyAnExactMatchAndFollowsThatGenerationUntilRemoval() {
        when(connections.checkGrantDeadline("org", "dev", "alice", null))
                .thenReturn(check(PERMANENT, 40L, null), check(SCHEDULED, 41L, END.plusSeconds(1)),
                        check(SCHEDULED, 42L, END));
        Instant renewedEnd = END.plusSeconds(120);
        when(connections.checkGrantDeadline("org", "dev", "alice", 42L))
                .thenReturn(check(OVERDUE, 42L, END), check(SCHEDULED, 42L, renewedEnd),
                        check(OVERDUE, 42L, renewedEnd), check(PERMANENT, 42L, null),
                        check(REMOVED, 42L, renewedEnd));

        reconcile(0);
        assertObservation("Approved", "permanent", null, null);
        reconcile(60);
        assertObservation("Approved", "mismatch", null, END.plusSeconds(1));
        reconcile(120);
        assertObservation("Fulfilled", "scheduled", 42L, END);
        reconcile(600);
        assertObservation("Fulfilled", "overdue", 42L, END);
        reconcile(660);
        assertObservation("Fulfilled", "mismatch", 42L, renewedEnd);
        reconcile(720);
        assertObservation("Fulfilled", "overdue_mismatch", 42L, renewedEnd);
        reconcile(780);
        assertObservation("Fulfilled", "permanent", 42L, null);
        reconcile(840);
        assertObservation("Fulfilled", "removed", 42L, renewedEnd);
        reconcile(900);
        verify(connections, times(5)).checkGrantDeadline("org", "dev", "alice", 42L);
        assertThat(db.queryForList("SELECT state FROM request_history WHERE request_id = ? ORDER BY id", String.class, request))
                .containsExactly("Approved", "Fulfilled");
    }

    @Test
    void anUntrackedHistoricalRemovalDoesNotConfirmRemovalOfTheApprovedGrant() {
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(REMOVED, 41L, END));
        when(connections.checkGrant("org", "dev", "alice")).thenReturn(new GrantCheck(attempt, GrantStatus.ABSENT));

        reconcile(0);

        assertObservation("Approved", "unavailable", null, null);
        assertThat(db.queryForList("SELECT state FROM request_history WHERE request_id = ? ORDER BY id", String.class, request))
                .containsExactly("Approved");
    }

    @ParameterizedTest
    @EnumSource(value = DeadlineStatus.class, names = {"PERMANENT", "SCHEDULED", "OVERDUE"})
    void closesAnElapsedApprovalWhenTheCurrentGrantDoesNotMatch(DeadlineStatus status) {
        Instant recordedEnd = status == PERMANENT ? null : END.minusSeconds(1);
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(status, 42L, recordedEnd));
        String observedStatus = switch (status) {
            case PERMANENT -> "permanent";
            case OVERDUE -> "overdue_mismatch";
            default -> "mismatch";
        };

        reconcile(599);
        assertObservation("Approved", observedStatus, null, recordedEnd);
        reconcile(659);
        assertObservation("Closed", observedStatus, null, recordedEnd);
        assertElapsedClosure();
    }

    @ParameterizedTest
    @EnumSource(value = DeadlineStatus.class, names = {"SCHEDULED", "OVERDUE"})
    void fulfilsAnExactMatchEvenWhenFirstObservedAfterTheApprovedEnd(DeadlineStatus status) {
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(status, 42L, END));

        reconcile(601);

        assertObservation("Fulfilled", status == SCHEDULED ? "scheduled" : "overdue", 42L, END);
    }

    @Test
    void closesAtTheApprovedEndOnlyAfterGrantStatusConfirmsAbsence() {
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(REMOVED, 41L, END));
        when(connections.checkGrant("org", "dev", "alice"))
                .thenReturn(new GrantCheck(attempt, GrantStatus.ABSENT));

        reconcile(540);
        assertObservation("Approved", "unavailable", null, null);
        reconcile(600);
        assertObservation("Closed", "unavailable", null, null);
        assertElapsedClosure();
        assertThat(db.queryForObject("SELECT grant_absent_attempt FROM access_requests WHERE id = ?", UUID.class, request))
                .isNull();
    }

    @Test
    void aLookupCrossingTheApprovedEndDoesNotCloseUntilTheNextScan() {
        Instant recordedEnd = END.minusSeconds(2);
        when(connections.checkGrantDeadline("org", "dev", "alice", null))
                .thenReturn(check(OVERDUE, 42L, recordedEnd));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(END.minusSeconds(1), END.plusSeconds(1));

        new RequestReconciliation(db, connections, clock, issuer, Duration.ofMinutes(1)).checkDue();

        assertObservation("Approved", "overdue_mismatch", null, recordedEnd);
        Instant nextScan = END.plusSeconds(59);
        Instant responseAt = nextScan.plusSeconds(2);
        when(clock.instant()).thenReturn(nextScan, responseAt);

        new RequestReconciliation(db, connections, clock, issuer, Duration.ofMinutes(1)).checkDue();

        assertObservation("Closed", "overdue_mismatch", null, recordedEnd);
        assertElapsedClosure();
        assertThat(db.queryForObject("""
                SELECT recorded_at FROM request_history WHERE request_id = ? AND state = 'Closed'
                """, Timestamp.class, request)).isEqualTo(Timestamp.from(responseAt));
    }

    @Test
    void leavesAnElapsedApprovalOpenUntilTheConnectionSuppliesAuthoritativeEvidence() {
        when(connections.checkGrantDeadline("org", "dev", "alice", null))
                .thenThrow(new OrganisationConnections.MetadataUnavailable())
                .thenReturn(new DeadlineCheck(attempt, new DeadlineObservation(UNAVAILABLE, null)));
        when(connections.checkGrant("org", "dev", "alice"))
                .thenThrow(new OrganisationConnections.MetadataUnavailable())
                .thenReturn(new GrantCheck(attempt, GrantStatus.GRANTED))
                .thenReturn(new GrantCheck(UUID.randomUUID(), GrantStatus.ABSENT));

        reconcile(600);
        assertObservation("Approved", null, null, null);
        reconcile(660);
        assertObservation("Approved", "unavailable", null, null);
        reconcile(720);
        assertObservation("Approved", "unavailable", null, null);
        reconcile(780);
        assertObservation("Approved", "unavailable", null, null);
        assertThat(db.queryForList("SELECT state FROM request_history WHERE request_id = ? ORDER BY id", String.class, request))
                .containsExactly("Approved");
    }

    private void assertElapsedClosure() {
        var history = db.queryForList("""
                SELECT state, approved_end_at, closure_reason FROM request_history WHERE request_id = ? ORDER BY id
                """, request);
        assertThat(history).hasSize(2);
        assertThat(history.getFirst().get("state")).isEqualTo("Approved");
        assertThat(history.getFirst().get("approved_end_at")).isEqualTo(Timestamp.from(END));
        assertThat(history.getLast().get("state")).isEqualTo("Closed");
        assertThat(history.getLast().get("closure_reason"))
                .isEqualTo("The approved temporary access period ended without a matching grant.");
    }

    @Test
    void discardsAnExactObservationWhenTheConnectionIsReplaced() {
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenAnswer(call -> {
            db.update("UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ?", UUID.randomUUID(), issuer);
            return check(SCHEDULED, 42L, END);
        });
        reconcile(0);
        assertObservation("Approved", null, null, null);
    }

    @Test
    void directGrantPreservesTheRequestedEndWithoutCreatingATemporaryAgreement() {
        UUID pending = pendingTemporaryRequest();
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(PERMANENT, 40L, null));
        when(connections.checkGrant("org", "dev", "bob")).thenReturn(new GrantCheck(attempt, GrantStatus.GRANTED));

        reconcile(0);

        var row = db.queryForMap("""
                SELECT r.state, r.requested_end_at, r.tracked_grant_generation, h.approved_end_at
                FROM access_requests r JOIN request_history h ON h.request_id = r.id WHERE r.id = ?
                """, pending);
        assertThat(row.get("state")).isEqualTo("Access already granted");
        assertThat(row.get("requested_end_at")).isEqualTo(Timestamp.from(END));
        assertThat(row.get("tracked_grant_generation")).isNull();
        assertThat(row.get("approved_end_at")).isNull();
    }

    @Test
    void directGrantCheckCannotFulfilATemporaryApprovalMadeDuringTheLookup() {
        UUID pending = pendingTemporaryRequest();
        when(connections.checkGrantDeadline("org", "dev", "alice", null)).thenReturn(check(PERMANENT, 40L, null));
        when(connections.checkGrant("org", "dev", "bob")).thenAnswer(call -> {
            db.update("UPDATE access_requests SET state = 'Approved' WHERE id = ?", pending);
            db.update("""
                    INSERT INTO request_history (request_id, state, actor_id, recorded_at, approved_end_at)
                    VALUES (?, 'Approved', 'reviewer', ?, ?)
                    """, pending, Timestamp.from(NOW), Timestamp.from(END));
            return new GrantCheck(attempt, GrantStatus.GRANTED);
        });

        reconcile(0);

        assertThat(db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, pending))
                .isEqualTo("Approved");
    }

    private UUID pendingTemporaryRequest() {
        UUID pending = UUID.randomUUID();
        db.update("""
                INSERT INTO access_requests
                    (id, issuer, org_id, env_id, requester_id, label, state, next_check_at, requested_end_at)
                VALUES (?, ?, 'org', 'dev', 'bob', 'Development', 'Pending', ?, ?)
                """, pending, issuer, Timestamp.from(NOW), Timestamp.from(END));
        return pending;
    }

    private DeadlineCheck check(DeadlineStatus status, long generation, Instant end) {
        return new DeadlineCheck(attempt, new DeadlineObservation(status, generation, end, true));
    }

    private void reconcile(long seconds) {
        new RequestReconciliation(db, connections, Clock.fixed(NOW.plusSeconds(seconds), ZoneOffset.UTC),
                issuer, Duration.ofMinutes(1)).checkDue();
    }

    private void assertObservation(String state, String status, Long generation, Instant end) {
        var row = db.queryForMap("""
                SELECT state, observed_deadline_status, tracked_grant_generation, recorded_end_at
                FROM access_requests WHERE id = ?
                """, request);
        assertThat(row.get("state")).isEqualTo(state);
        assertThat(row.get("observed_deadline_status")).isEqualTo(status);
        assertThat(row.get("tracked_grant_generation")).isEqualTo(generation);
        assertThat(row.get("recorded_end_at")).isEqualTo(end == null ? null : Timestamp.from(end));
    }
}
