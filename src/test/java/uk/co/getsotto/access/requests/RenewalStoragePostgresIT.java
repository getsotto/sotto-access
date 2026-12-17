package uk.co.getsotto.access.requests;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RenewalStoragePostgresIT {
    @Test
    void oneOpenRenewalSurvivesItsPredecessorAndKeepsItsDecisionHistory() {
        try (var postgres = new PostgreSQLContainer(
                "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8")) {
            postgres.start();
            var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
            Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
            source.setSchema("access");
            var db = new JdbcTemplate(source);
            db.update("INSERT INTO organisation_connections (issuer, org_id) VALUES ('fixture', 'internal')");
            db.update("""
                    INSERT INTO environment_publications (issuer, org_id, env_id, label)
                    VALUES ('fixture', 'internal', 'dev', 'Development')
                    """);
            UUID original = UUID.randomUUID();
            db.update("""
                    INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, state)
                    VALUES (?, 'fixture', 'internal', 'dev', 'member', 'Development', 'Fulfilled')
                    """, original);
            UUID renewal = UUID.randomUUID();
            assertThatThrownBy(() -> insert(db, renewal, original, "2099-12-01T10:00:00Z"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            insert(db, renewal, original, "2099-12-02T10:00:00Z");
            assertThat(db.queryForObject("SELECT review_policy_version FROM access_requests WHERE id = ?",
                    Long.class, original)).isNull();
            assertThat(db.queryForObject("SELECT review_policy_version FROM access_renewal_requests WHERE id = ?",
                    Long.class, renewal)).isNull();
            db.update("""
                    INSERT INTO environment_review_policies
                        (issuer, org_id, env_id, version, review_instructions, author_id)
                    VALUES ('fixture', 'internal', 'dev', 1, 'Link the development ticket.', 'owner')
                    """);
            db.update("""
                    INSERT INTO environment_publications (issuer, org_id, env_id, label)
                    VALUES ('fixture', 'internal', 'prod', 'Production')
                    """);
            db.update("""
                    INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id)
                    VALUES ('fixture', 'internal', 'prod', 2, 'owner')
                    """);
            UUID group = UUID.randomUUID();
            db.update("INSERT INTO organisation_connections (issuer, org_id) VALUES ('fixture', 'other')");
            db.update("INSERT INTO reviewer_groups VALUES ('fixture', 'other', ?, 'Reviewers')", group);
            assertThatThrownBy(() -> db.update("""
                    UPDATE environment_review_policies SET reviewer_group_id = ? WHERE env_id = 'dev'
                    """, group)).isInstanceOf(DataIntegrityViolationException.class);
            db.update("INSERT INTO reviewer_groups VALUES ('fixture', 'internal', ?, 'Reviewers')", group);
            db.update("INSERT INTO reviewer_group_members VALUES ('fixture', 'internal', ?, 'reviewer')", group);
            assertThatThrownBy(() -> db.update(
                    "INSERT INTO reviewer_group_members VALUES ('fixture', 'internal', ?, 'reviewer')", group))
                    .isInstanceOf(DataIntegrityViolationException.class);
            db.update("UPDATE environment_review_policies SET reviewer_group_id = ? WHERE env_id = 'dev'", group);
            assertThat(db.queryForObject("""
                    SELECT reviewer_threshold FROM environment_review_policies WHERE env_id = 'dev' AND version = 1
                    """, Integer.class)).isEqualTo(1);
            db.update("""
                    INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id, reviewer_threshold)
                    VALUES ('fixture', 'internal', 'dev', 3, 'owner', 2)
                    """);
            assertThatThrownBy(() -> db.update("""
                    INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id, reviewer_threshold)
                    VALUES ('fixture', 'internal', 'dev', 4, 'owner', 11)
                    """)).isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.update("""
                    UPDATE access_renewal_requests SET review_policy_version = 2 WHERE id = ?
                    """, renewal)).isInstanceOf(DataIntegrityViolationException.class);
            db.update("UPDATE access_requests SET review_policy_version = 1 WHERE id = ?", original);
            db.update("UPDATE access_renewal_requests SET review_policy_version = 1 WHERE id = ?", renewal);
            assertThatThrownBy(() -> db.update("DELETE FROM environment_review_policies"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            appendDecision(db, renewal, "2099-12-02T09:00:00Z");
            db.update("UPDATE access_renewal_requests SET state = 'Approved' WHERE id = ?", renewal);
            assertThatThrownBy(() -> insert(db, UUID.randomUUID(), null, "2099-12-03T10:00:00Z"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.update("DELETE FROM renewal_history WHERE renewal_id = ?", renewal))
                    .isInstanceOf(DataAccessException.class);

            db.update("DELETE FROM access_requests WHERE id = ?", original);
            assertThat(db.queryForObject("""
                    SELECT predecessor_request_id IS NULL AND grant_generation = 42 AND deadline_revision = 0
                        AND review_policy_version = 1
                        AND (SELECT reviewer_threshold FROM environment_review_policies
                             WHERE env_id = 'dev' AND version = 1) = 1
                    FROM access_renewal_requests WHERE id = ?
                    """, Boolean.class, renewal)).isTrue();
            assertThat(db.queryForObject("SELECT state FROM renewal_history WHERE renewal_id = ?", String.class, renewal))
                    .isEqualTo("Approved");

            db.update("UPDATE access_renewal_requests SET state = 'Superseded' WHERE id = ?", renewal);
            insert(db, UUID.randomUUID(), null, "2099-12-03T10:00:00Z");
            db.update("DELETE FROM organisation_connections WHERE issuer = 'fixture' AND org_id = 'internal'");
            assertThat(db.queryForObject("SELECT count(*) FROM access_renewal_requests", Long.class)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM renewal_history", Long.class)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM environment_review_policies", Long.class)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM reviewer_group_members", Long.class)).isZero();
            assertThat(db.queryForObject("SELECT org_id FROM reviewer_groups", String.class)).isEqualTo("other");
        }
    }

    private static void insert(JdbcTemplate db, UUID id, UUID predecessor, String requestedEnd) {
        db.update("""
                INSERT INTO access_renewal_requests (
                   id, issuer, org_id, env_id, requester_id, predecessor_request_id,
                   grant_generation, deadline_revision, grant_end_at, requested_end_at
                ) VALUES (?, 'fixture', 'internal', 'dev', 'member', ?, 42, 0, '2099-12-01T10:00:00Z', ?::timestamptz)
                """, id, predecessor, requestedEnd);
    }

    private static void appendDecision(JdbcTemplate db, UUID renewal, String approvedEnd) {
        db.update("""
                INSERT INTO renewal_history (renewal_id, state, actor_id, approved_end_at)
                VALUES (?, 'Approved', 'owner', ?::timestamptz)
                """, renewal, approvedEnd);
    }
}
