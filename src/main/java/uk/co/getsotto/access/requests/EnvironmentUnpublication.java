package uk.co.getsotto.access.requests;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class EnvironmentUnpublication {
    record Preview(String label, long version, long pending, long approved) {}

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    EnvironmentUnpublication(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction) {
        this.connections = connections;
        this.db = db;
        // The closure query needs a new snapshot after waiting for an in-flight submission.
        this.transaction = new TransactionTemplate(transaction.getTransactionManager(), transaction);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    private Member manager(SottoIdentity actor, String org, String env) {
        Member member = connections.requireMember(org, actor);
        if (!member.scope().role().isAdminOrOwner()) throw new AccessDeniedException("Publication management requires an admin or owner");
        if (!ConnectionApi.identifier(env)) throw new AccessRequests.Missing();
        try {
            if (!member.scope().ownsEnvironment(env)) throw new AccessRequests.Missing();
        } catch (Failure failure) {
            throw new MetadataUnavailable();
        }
        if (connections.cloudPolicyEnabled() && !connections.eligibility(org, actor, member.activeAttempt()).unpublish()) {
            throw new AccessDeniedException("Your current permissions do not allow unpublishing this environment");
        }
        return member;
    }

    Preview preview(SottoIdentity actor, String org, String env) {
        Member member = manager(actor, org, env);
        var preview = db.query("""
                SELECT p.label, p.publication_version, count(*) FILTER (WHERE r.state = 'Pending'),
                       count(*) FILTER (WHERE r.state = 'Approved')
                FROM environment_publications p JOIN available_organisation_connections c USING (issuer, org_id)
                LEFT JOIN LATERAL (
                    SELECT state::text FROM access_requests
                    WHERE (issuer, org_id, env_id) = (p.issuer, p.org_id, p.env_id) AND state IN ('Pending', 'Approved')
                    UNION ALL
                    SELECT state::text FROM access_renewal_requests
                    WHERE (issuer, org_id, env_id) = (p.issuer, p.org_id, p.env_id) AND state IN ('Pending', 'Approved')
                ) r ON true
                WHERE p.issuer = ? AND p.org_id = ? AND p.env_id = ? AND p.published AND c.active_attempt = ?
                GROUP BY p.label, p.publication_version
                """, rs -> rs.next() ? new Preview(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)) : null,
                member.issuer(), member.org(), env, member.activeAttempt());
        if (preview == null) throw new AccessRequests.Missing();
        return preview;
    }

    void confirm(SottoIdentity actor, String org, String env, long version) {
        Member member = manager(actor, org, env);
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(member);
            // Intake holds a shared lock on this publication until submission commits.
            // A separate statement after the update sees every submission that won that race.
            int matched = db.update("""
                    UPDATE environment_publications SET published = false
                    WHERE issuer = ? AND org_id = ? AND env_id = ? AND publication_version = ?
                    """, member.issuer(), member.org(), env, version);
            if (matched == 0) throw new AccessRequests.Missing();
            db.update("""
                    WITH closed AS (
                        UPDATE access_requests SET state = 'Closed'
                        WHERE issuer = ? AND org_id = ? AND env_id = ? AND state IN ('Pending', 'Approved')
                        RETURNING id
                    )
                    INSERT INTO request_history (request_id, state, actor_id, recorded_at, closure_reason)
                    SELECT id, 'Closed', ?, clock_timestamp(), 'This environment is no longer accepting requests.' FROM closed
                    """, member.issuer(), member.org(), env, actor.userId());
            db.update("""
                    WITH closed AS (
                        UPDATE access_renewal_requests SET state = 'Closed'
                        WHERE issuer = ? AND org_id = ? AND env_id = ? AND state IN ('Pending', 'Approved')
                        RETURNING id
                    )
                    INSERT INTO renewal_history (renewal_id, state, actor_id, recorded_at)
                    SELECT id, 'Closed', ?, clock_timestamp() FROM closed
                    """, member.issuer(), member.org(), env, actor.userId());
        });
    }
}
