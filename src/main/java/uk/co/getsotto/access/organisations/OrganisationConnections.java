package uk.co.getsotto.access.organisations;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;
import uk.co.getsotto.access.sotto.SottoClient.Kind;

/** Sotto supplies lifecycle facts. Local credentials become usable only after a confirmation receipt. */
public class OrganisationConnections {
    public enum State { ACTIVE, PAUSED, UNAVAILABLE, RESTART, FORBIDDEN }
    public record Attempt(String org, UUID id) implements java.io.Serializable {}
    private record Stored(UUID id, CredentialKeys.Sealed secret, boolean verified) {}
    private static final Set<String> ENDED = Set.of("access_attempt_expired", "access_attempt_revoked",
            "access_attempt_superseded", "access_attempt_unavailable");

    private static final Logger LOG = LoggerFactory.getLogger(OrganisationConnections.class);
    private final String issuer;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final CredentialKeys keys;
    private final ConnectionApi sotto;
    private final boolean cloudPolicyEnabled;

    OrganisationConnections(String issuer, JdbcTemplate db, TransactionTemplate transaction, CredentialKeys keys,
            ConnectionApi sotto, boolean cloudPolicyEnabled) {
        this.issuer = issuer;
        this.db = db;
        this.transaction = transaction;
        this.keys = keys;
        this.sotto = sotto;
        this.cloudPolicyEnabled = cloudPolicyEnabled;
    }

    @Transactional(rollbackFor = Failure.class)
    public Attempt stage(String code) throws Failure {
        // The organisation is unknown until redemption returns. Concurrent setups share this lock.
        db.query("SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 0))", (rs, i) -> 0, issuer);
        var stage = sotto.redeem(code);
        // Lock an existing parent as well as a new one until the attempt is attached.
        // A concurrent final rejection may otherwise discard an empty first setup between the two writes.
        int available = db.update("""
                INSERT INTO organisation_connections (issuer, org_id) VALUES (?, ?)
                ON CONFLICT (issuer, org_id) DO UPDATE SET org_id = EXCLUDED.org_id
                WHERE organisation_connections.restore_check_at IS NULL
                """, issuer, stage.org());
        if (available == 0) throw new MetadataUnavailable();
        var sealed = keys.seal(issuer, stage.org(), stage.attempt(), stage.token());
        db.update("""
                INSERT INTO connection_attempts (issuer, org_id, attempt_id, key_id, credential)
                VALUES (?, ?, ?, ?, ?)
                """, issuer, stage.org(), stage.attempt(), sealed.keyId(), sealed.bytes());
        return new Attempt(stage.org(), stage.attempt());
    }

    public State resume(Attempt attempt) {
        // Commit verification before sending confirm. After a lost confirm response Sotto accepts
        // another confirmation for the same attempt, but no longer accepts its staged verification.
        State first = transaction.execute(tx -> advance(attempt, false));
        if (first != null) return first;
        return transaction.execute(tx -> advance(attempt, true));
    }

    private State advance(Attempt attempt, boolean confirm) {
        if (!lockTenant(attempt.org())) return State.RESTART;
        Stored stored = db.query("""
                SELECT attempt_id, key_id, credential, verified FROM connection_attempts
                WHERE issuer = ? AND org_id = ? AND attempt_id = ?
                """, rs -> rs.next() ? stored(rs) : null, issuer, attempt.org(), attempt.id());
        if (stored == null) {
            return checkReceipt(attempt);
        }
        try {
            if (!stored.verified()) {
                String token = keys.open(issuer, attempt.org(), attempt.id(), stored.secret());
                try {
                    sotto.verify(attempt.id(), token);
                } catch (Failure verification) {
                    // A restored backup can predate verification even after Sotto activated the
                    // credential. Its confirm endpoint checks the current receipt before expiry.
                    if (verification.kind() != Kind.UNAUTHENTICATED && !ended(verification)) throw verification;
                    sotto.confirm(attempt.id(), token);
                }
                db.update("UPDATE connection_attempts SET verified = true WHERE issuer = ? AND attempt_id = ?",
                        issuer, attempt.id());
                db.update("""
                        UPDATE organisation_connections SET next_lifecycle_check = now()
                        WHERE issuer = ? AND org_id = ? AND next_lifecycle_check IS NULL
                        """, issuer, attempt.org());
                return null;
            }
            if (!confirm) return null;
            String token = keys.open(issuer, attempt.org(), attempt.id(), stored.secret());
            UUID receipt = sotto.confirm(attempt.id(), token);
            db.update("""
                    UPDATE organisation_connections SET connection_id = ?, active_attempt = ?, key_id = ?, credential = ?
                    WHERE issuer = ? AND org_id = ?
                    """, receipt, attempt.id(), stored.secret().keyId(), stored.secret().bytes(), issuer, attempt.org());
            removeAttempt(attempt);
            return State.ACTIVE;
        } catch (Failure failure) {
            if (ended(failure)) {
                removeAttempt(attempt);
                // Before verification there is no prior link for a signed status lookup.
                // Only discard the empty setup record. A previously verified or migrated tenant stays scheduled.
                db.update("""
                        DELETE FROM organisation_connections c WHERE c.issuer = ? AND c.org_id = ?
                        AND c.next_lifecycle_check IS NULL AND c.active_attempt IS NULL AND NOT c.purge_confirmed
                        AND NOT EXISTS (SELECT FROM connection_attempts a WHERE (a.issuer, a.org_id) = (c.issuer, c.org_id))
                        AND NOT EXISTS (SELECT FROM environment_publications p WHERE (p.issuer, p.org_id) = (c.issuer, c.org_id))
                        """, issuer, attempt.org());
                return State.RESTART;
            }
        } catch (CredentialKeys.KeyUnavailable failure) {
            // A restored database may be waiting for its matching operator key.
        }
        defer(attempt);
        return State.UNAVAILABLE;
    }

    public static boolean ended(Failure failure) {
        return failure.kind() == Kind.FORBIDDEN || (failure.kind() == Kind.CONFLICT
                && failure.code() != null && ENDED.contains(failure.code()));
    }

    private void defer(Attempt attempt) {
        db.update("UPDATE connection_attempts SET retry_at = now() + interval '1 minute' WHERE issuer = ? AND attempt_id = ?",
                issuer, attempt.id());
    }

    private void removeAttempt(Attempt attempt) {
        db.update("DELETE FROM connection_attempts WHERE issuer = ? AND attempt_id = ?", issuer, attempt.id());
    }

    private boolean lockTenant(String org) {
        return Boolean.TRUE.equals(db.query("""
                SELECT 1 FROM available_organisation_connections WHERE issuer = ? AND org_id = ? AND NOT purge_confirmed FOR UPDATE
                """, (ResultSet rs) -> rs.next(), issuer, org));
    }

    private static Stored stored(ResultSet rs) throws SQLException {
        return new Stored(rs.getObject(1, UUID.class), new CredentialKeys.Sealed(rs.getString(2), rs.getBytes(3)),
                rs.getBoolean(4));
    }

    private record Active(UUID attempt, UUID connection, CredentialKeys.Sealed secret) {}

    private Active active(String org) {
        return db.query("""
                SELECT active_attempt, connection_id, key_id, credential FROM available_organisation_connections
                WHERE issuer = ? AND org_id = ? AND active_attempt IS NOT NULL
                """, rs -> rs.next() ? new Active(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        new CredentialKeys.Sealed(rs.getString(3), rs.getBytes(4))) : null, issuer, org);
    }

    private void clear(String org, Active previous) {
        // A concurrent reconnect may already have replaced the credential since this status call began.
        db.update("""
                UPDATE organisation_connections SET connection_id = NULL, active_attempt = NULL,
                    key_id = NULL, credential = NULL WHERE issuer = ? AND org_id = ? AND active_attempt = ?
                """, issuer, org, previous.attempt());
    }

    private State checkReceipt(Attempt attempt) {
        Active current = active(attempt.org());
        if (current != null && !attempt.id().equals(current.attempt())) return State.RESTART;
        try {
            var lifecycle = sotto.lifecycle(attempt.org());
            if (lifecycle == ConnectionApi.Lifecycle.PURGED) {
                OrganisationPurge.confirm(db, issuer, attempt.org());
                return State.RESTART;
            }
            if (lifecycle == ConnectionApi.Lifecycle.DISCONNECTED) {
                if (current != null) clear(attempt.org(), current);
                return State.PAUSED;
            }
            if (current == null) return State.RESTART;
            if (lifecycle != ConnectionApi.Lifecycle.CONNECTED) return State.UNAVAILABLE;
            String token = keys.open(issuer, attempt.org(), attempt.id(), current.secret());
            UUID receipt = sotto.confirm(attempt.id(), token);
            return receipt.equals(current.connection()) ? State.ACTIVE : State.UNAVAILABLE;
        } catch (Failure failure) {
            // A first setup which ended before confirmation has neither a local credential
            // nor a prior link in Sotto. There is no local attempt left for the browser to retry.
            if (current == null && failure.kind() == Kind.NOT_FOUND) return State.RESTART;
            return ended(failure) ? State.RESTART : State.UNAVAILABLE;
        } catch (CredentialKeys.KeyUnavailable failure) {
            return State.UNAVAILABLE;
        }
    }

    public State forMember(String org, SottoIdentity actor) {
        try {
            requireMember(org, actor);
            return State.ACTIVE;
        } catch (AccessDeniedException denied) {
            return State.FORBIDDEN;
        } catch (MetadataUnavailable | DataAccessResourceFailureException failure) {
            return State.UNAVAILABLE;
        }
    }

    public static final class MetadataUnavailable extends RuntimeException {}

    public record Member(String issuer, String org, UUID activeAttempt, ConnectionApi.Membership scope) {}

    /** Call within the publication transaction after completing any Sotto lookups. */
    public void lockActive(Member member) {
        boolean active = Boolean.TRUE.equals(db.query("""
                SELECT 1 FROM available_organisation_connections
                WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                """, (ResultSet rs) -> rs.next(), member.issuer(), member.org(), member.activeAttempt()));
        if (!active) throw new MetadataUnavailable();
    }

    public record ReadinessCheck(UUID activeAttempt, Optional<ConnectionApi.Readiness> facts) {}

    public record GrantCheck(UUID activeAttempt, ConnectionApi.GrantStatus status) {}

    public GrantCheck checkGrant(String org, String environment, String requester) {
        return withActive(org, (attempt, token) -> new GrantCheck(attempt, sotto.grantStatus(org, token, environment, requester)));
    }

    public record DeadlineCheck(UUID activeAttempt, ConnectionApi.DeadlineObservation observation) {}

    public ConnectionApi.ReviewerThreshold reviewerThreshold(String org, UUID expectedAttempt, String environment,
                                                            String requester, int threshold, List<String> candidateIds) {
        return withActive(org, (attempt, token) -> {
            if (!attempt.equals(expectedAttempt)) throw new MetadataUnavailable();
            return sotto.reviewerThreshold(org, token, environment, requester, threshold, candidateIds);
        });
    }

    public ConnectionApi.InventoryPage inventoryPage(Member owner, String environment, UUID campaign, String actor,
            String authorisation, UUID snapshot, String after) {
        return withActive(owner.org(), (attempt, token) -> {
            if (!attempt.equals(owner.activeAttempt())) throw new MetadataUnavailable();
            return sotto.inventoryPage(owner.org(), token, environment, campaign, actor, authorisation, snapshot, after);
        });
    }

    public ConnectionApi.InventoryObservation grantInventoryObservation(String org, UUID expectedAttempt,
            String environment, String user) {
        return withActive(org, (attempt, token) -> {
            if (!attempt.equals(expectedAttempt)) throw new MetadataUnavailable();
            return sotto.grantInventoryObservation(org, token, environment, user);
        });
    }

    public boolean temporarySupported(String org, UUID expectedAttempt, String environment, String requester) {
        return withActive(org, (attempt, token) -> {
            if (!attempt.equals(expectedAttempt)) throw new MetadataUnavailable();
            return sotto.grantDeadlineStatus(org, token, environment, requester, null).supported();
        });
    }

    public DeadlineCheck checkGrantDeadline(String org, String environment, String requester, Long trackedGeneration) {
        return withActive(org, (attempt, token) -> new DeadlineCheck(attempt,
                sotto.grantDeadlineStatus(org, token, environment, requester, trackedGeneration)));
    }

    public ReadinessCheck readiness(String org, SottoIdentity actor, String environment) {
        return withActive(org, actor, (attempt, token) -> {
            var facts = sotto.readiness(org, token, actor.userId(), environment);
            // A foreign environment supplies no membership fact. Preserve the organisation access check on that path.
            if (facts.isEmpty() && sotto.membership(org, token, actor.userId()).isEmpty()) throw denied();
            return new ReadinessCheck(attempt, facts);
        });
    }

    public boolean cloudPolicyEnabled() { return cloudPolicyEnabled; }

    public ConnectionApi.Eligibility eligibility(String org, SottoIdentity actor, UUID expectedAttempt) {
        return withActive(org, actor, (attempt, token) -> {
            if (!attempt.equals(expectedAttempt)) throw new MetadataUnavailable();
            return sotto.eligibility(org, token, actor.userId());
        });
    }

    public Member requireMember(String org, SottoIdentity actor) {
        return withActive(org, actor, (attempt, token) -> new Member(issuer, org, attempt,
                sotto.membership(org, token, actor.userId()).orElseThrow(OrganisationConnections::denied)));
    }

    @FunctionalInterface
    private interface ScopedLookup<T> { T read(UUID attempt, String token) throws Failure; }

    private <T> T withActive(String org, SottoIdentity actor, ScopedLookup<T> lookup) {
        if (actor == null || !issuer.equals(actor.issuer()) || !ConnectionApi.identifier(actor.userId())) throw denied();
        return withActive(org, lookup);
    }

    private <T> T withActive(String org, ScopedLookup<T> lookup) {
        if (!ConnectionApi.identifier(org)) throw denied();
        Active current = active(org);
        if (current == null) throw denied();
        try {
            switch (sotto.lifecycle(org)) {
                case PURGED -> {
                    OrganisationPurge.confirm(db, issuer, org);
                    throw denied();
                }
                case DISCONNECTED -> {
                    clear(org, current);
                    throw denied();
                }
                case DELETION_PENDING -> throw new MetadataUnavailable();
                case CONNECTED -> { }
            }
            String token = keys.open(issuer, org, current.attempt(), current.secret());
            return lookup.read(current.attempt(), token);
        } catch (Failure | CredentialKeys.KeyUnavailable failure) {
            throw new MetadataUnavailable();
        }
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("Current organisation membership required");
    }

    public void retryPending() {
        var due = db.query("""
                SELECT org_id, attempt_id FROM connection_attempts JOIN available_organisation_connections USING (issuer, org_id)
                WHERE issuer = ? AND retry_at <= now() ORDER BY retry_at, attempt_id LIMIT 16
                """, (rs, index) -> new Attempt(rs.getString(1), rs.getObject(2, UUID.class)), issuer);
        for (var attempt : due) {
            try {
                // Commit the next retry time before taking a tenant lock or making a network call.
                // A rollback or process exit then leaves this row behind the other due tenants.
                int claimed = db.update("""
                        UPDATE connection_attempts SET retry_at = now() + interval '1 minute'
                        WHERE issuer = ? AND attempt_id = ? AND retry_at <= now()
                        """, issuer, attempt.id());
                if (claimed == 1) resume(attempt);
            } catch (DataAccessException | TransactionException failure) {
                LOG.warn("Could not recover organisation setup for attempt {}", attempt.id());
            }
        }
    }
}
