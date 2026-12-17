package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.ConnectionApi.Membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.ADMIN;
import static uk.co.getsotto.access.sotto.ConnectionApi.Role.OWNER;

class GrantReviewExportsPostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static final OffsetDateTime COMPLETED = OffsetDateTime.parse("2026-03-01T10:00:00Z");
    private static JdbcTemplate db;
    private static TransactionTemplate transaction;

    private final String issuer = "https://" + UUID.randomUUID() + ".test";
    private final SottoIdentity actor = new SottoIdentity(issuer, "owner");
    private final UUID campaign = UUID.randomUUID();
    private final UUID attempt = UUID.randomUUID();
    private final Membership membership = mock(Membership.class);
    private final OrganisationConnections connections = mock(OrganisationConnections.class);
    private final JsonMapper json = JsonMapper.builder().build();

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

    @Test
    void exportsAllDecisionsAndOriginalGrantFactsWithSafeDownloadHeaders() throws Exception {
        seed("Completed");
        var response = exportAt(COMPLETED.plusDays(89));
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"grant-review-evidence.json\"");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getContentType()).startsWith("application/json");

        var body = response.getContentAsString();
        var evidence = json.readTree(body);
        assertThat(evidence.at("/evidence/completedBy").asString()).isEqualTo("owner");
        assertThat(evidence.at("/scopes/0/environmentId").asString()).isEqualTo("environment");
        assertThat(evidence.at("/grants/0/subjectId").asString()).isEqualTo("subject");
        assertThat(evidence.at("/grants/0/generation").asLong()).isEqualTo(3);
        assertThat(evidence.at("/grants/0/revision").asLong()).isEqualTo(7);
        assertThat(evidence.path("decisions").size()).isEqualTo(2);
        assertThat(evidence.at("/decisions/0/decision").asString()).isEqualTo("INVESTIGATE");
        assertThat(evidence.at("/decisions/1/decision").asString()).isEqualTo("KEEP");
        assertThat(evidence.at("/decisions/1/reviewerId").asString()).isEqualTo("reviewer");
        assertThat(body).doesNotContain(issuer, attempt.toString(), campaign.toString(), "internal-grant", "private reason");
    }

    @Test
    void deniesExpiredIncompleteOrOutOfScopeEvidenceAndRequiresCurrentOwnerEligibility() throws Exception {
        seed("Completed");
        assertDenied(COMPLETED.plusDays(90));

        db.update("UPDATE grant_review_campaigns SET state = 'InReview' WHERE id = ?", campaign);
        assertDenied(COMPLETED);
        db.update("UPDATE grant_review_campaigns SET state = 'Completed' WHERE id = ?", campaign);

        when(connections.requireMember("org", actor)).thenReturn(new Member("https://other.test", "org", attempt, membership));
        assertDenied(COMPLETED);
        when(connections.requireMember("org", actor)).thenReturn(new Member(issuer, "other", attempt, membership));
        assertDenied(COMPLETED);
        var replacement = UUID.randomUUID();
        when(connections.requireMember("org", actor)).thenReturn(new Member(issuer, "org", replacement, membership));
        when(connections.eligibility("org", actor, replacement)).thenReturn(new Eligibility(false, false, true, false));
        assertDenied(COMPLETED);

        when(connections.requireMember("org", actor)).thenReturn(new Member(issuer, "org", attempt, membership));
        when(membership.role()).thenReturn(ADMIN);
        assertDenied(COMPLETED);
        when(membership.role()).thenReturn(OWNER);
        when(connections.eligibility("org", actor, attempt)).thenReturn(new Eligibility(false, false, false, false));
        assertDenied(COMPLETED);
    }

    private void assertDenied(OffsetDateTime time) throws Exception {
        var response = exportAt(time);
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("Content-Disposition")).isNull();
        assertThat(response.getContentAsString()).isEmpty();
    }

    private MockHttpServletResponse exportAt(OffsetDateTime time) throws Exception {
        var exports = new GrantReviewExports(connections, db, transaction, Clock.fixed(time.toInstant(), time.getOffset()), json);
        var response = new MockHttpServletResponse();
        new GrantReviewExportController(exports, json).export("org", campaign, actor, response);
        return response;
    }

    private void seed(String state) {
        when(connections.requireMember("org", actor)).thenReturn(new Member(issuer, "org", attempt, membership));
        when(membership.role()).thenReturn(OWNER);
        when(connections.eligibility("org", actor, attempt)).thenReturn(new Eligibility(false, false, true, false));
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, active_attempt, connection_id, key_id, credential)
                VALUES (?, 'org', ?, ?, 'test', decode('00','hex'))
                """, issuer, attempt, UUID.randomUUID());
        db.update("""
                INSERT INTO grant_review_campaigns (id, issuer, org_id, active_attempt, scheduled_for, created_at, state)
                VALUES (?, ?, 'org', ?, ?, ?, ?)
                """, campaign, issuer, attempt, COMPLETED, COMPLETED, state);
        db.update("""
                INSERT INTO grant_review_evidence (campaign_id, fetch_started_at, fetch_finished_at, imported_at,
                    imported_by, environment_count, grant_count, completed_at, completed_by)
                VALUES (?, ?, ?, ?, 'owner', 1, 1, ?, 'owner')
                """, campaign, COMPLETED, COMPLETED, COMPLETED, COMPLETED);
        db.update("""
                INSERT INTO grant_review_inventory_scopes (campaign_id, environment_id, snapshot, collection_started_at)
                VALUES (?, 'environment', ?, ?)
                """, campaign, UUID.randomUUID(), COMPLETED);
        db.update("""
                INSERT INTO grant_review_grants (campaign_id, grant_id, subject_id, environment_id, generation, revision, assigned_to)
                VALUES (?, 'internal-grant', 'subject', 'environment', 3, 7, 'reviewer')
                """, campaign);
        for (String decision : new String[] {"INVESTIGATE", "KEEP"}) {
            db.update("""
                    INSERT INTO grant_review_decisions (campaign_id, grant_id, reviewer_id, decision, reason, decided_at)
                    VALUES (?, 'internal-grant', 'reviewer', ?, 'private reason', ?)
                    """, campaign, decision, COMPLETED);
        }
    }
}
