package uk.co.getsotto.access.grantreviews;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.sotto.ConnectionApi.Role;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class GrantReviewExports {
    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final JsonMapper json;

    GrantReviewExports(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction,
            Clock clock, JsonMapper json) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
        this.clock = clock;
        this.json = json;
    }

    record Evidence(OffsetDateTime scheduledFor, OffsetDateTime createdAt, OffsetDateTime fetchStartedAt,
                    OffsetDateTime fetchFinishedAt, OffsetDateTime importedAt, String importedBy,
                    OffsetDateTime completedAt, String completedBy, int environmentCount, int grantCount) {}

    record Scope(String environmentId, OffsetDateTime collectionStartedAt) {}

    record Grant(String subjectId, String environmentId, long generation, long revision, String assignedTo) {}

    record Decision(String subjectId, String environmentId, String reviewerId, String decision,
                    OffsetDateTime decidedAt) {}

    void write(SottoIdentity actor, String org, UUID campaign, Supplier<JsonGenerator> download) {
        var member = connections.requireMember(org, actor);
        if (member.scope().role() != Role.OWNER
                || !connections.eligibility(org, actor, member.activeAttempt()).readHistory()) {
            throw unavailable();
        }

        transaction.executeWithoutResult(status -> {
            connections.lockActive(member);
            var now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            var evidence = db.query("""
                    SELECT c.scheduled_for, c.created_at, e.*
                    FROM grant_review_campaigns c
                    JOIN grant_review_evidence e ON e.campaign_id = c.id
                    WHERE (c.id, c.issuer, c.org_id, c.active_attempt) = (?, ?, ?, ?)
                      AND c.state = 'Completed' AND e.completed_at > ? AND e.completed_at <= ?
                    FOR SHARE OF c, e
                    """, (rs, row) -> new Evidence(time(rs, "scheduled_for"), time(rs, "created_at"),
                    time(rs, "fetch_started_at"), time(rs, "fetch_finished_at"), time(rs, "imported_at"),
                    rs.getString("imported_by"), time(rs, "completed_at"), rs.getString("completed_by"),
                    rs.getInt("environment_count"), rs.getInt("grant_count")),
                    campaign, member.issuer(), member.org(), member.activeAttempt(), now.minusDays(90), now)
                    .stream().findFirst().orElseThrow(GrantReviewExports::unavailable);

            var scopes = db.query("""
                    SELECT environment_id, collection_started_at FROM grant_review_inventory_scopes
                    WHERE campaign_id = ? ORDER BY environment_id LIMIT 11
                    """, (rs, row) -> new Scope(rs.getString("environment_id"), time(rs, "collection_started_at")),
                    campaign);
            var grants = db.query("""
                    SELECT subject_id, environment_id, generation, revision, assigned_to FROM grant_review_grants
                    WHERE campaign_id = ? ORDER BY environment_id, subject_id LIMIT 10001
                    """, (rs, row) -> new Grant(rs.getString("subject_id"), rs.getString("environment_id"),
                    rs.getLong("generation"), rs.getLong("revision"), rs.getString("assigned_to")), campaign);
            if (scopes.size() > 10 || grants.size() > 10_000 || scopes.size() != evidence.environmentCount()
                    || grants.size() != evidence.grantCount()) {
                throw unavailable();
            }

            try (var output = download.get()) {
                output.writeStartObject();
                output.writeName("evidence");
                json.writeValue(output, evidence);
                output.writeName("scopes");
                json.writeValue(output, scopes);
                output.writeName("grants");
                json.writeValue(output, grants);
                output.writeName("decisions");
                output.writeStartArray();
                writeDecisions(campaign, output);
                output.writeEndArray();
                output.writeEndObject();
            }
        });
    }

    private void writeDecisions(UUID campaign, JsonGenerator output) {
        var writer = json.writer().without(SerializationFeature.FLUSH_AFTER_WRITE_VALUE);
        db.query(connection -> {
            var statement = connection.prepareStatement("""
                    SELECT g.subject_id, g.environment_id, d.reviewer_id, d.decision, d.decided_at
                    FROM grant_review_decisions d
                    JOIN grant_review_grants g ON (g.campaign_id, g.grant_id) = (d.campaign_id, d.grant_id)
                    WHERE d.campaign_id = ?
                    ORDER BY d.id
                    """);
            statement.setObject(1, campaign);
            statement.setFetchSize(100);
            return statement;
        }, (RowCallbackHandler) rs -> writer.writeValue(output, new Decision(rs.getString("subject_id"),
                rs.getString("environment_id"), rs.getString("reviewer_id"), rs.getString("decision"),
                time(rs, "decided_at"))));
    }

    private static OffsetDateTime time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class);
    }

    private static AccessDeniedException unavailable() {
        return new AccessDeniedException("Grant review evidence is unavailable.");
    }
}
