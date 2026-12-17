package uk.co.getsotto.access.sotto;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
public class ConnectionApi {
    private final SottoClient client;

    ConnectionApi(SottoClient client) { this.client = client; }

    public record Stage(String org, UUID attempt, String token) {
        @Override public String toString() { return "Stage[redacted]"; }
    }

    public Stage redeem(String code) throws SottoClient.Failure {
        var data = client.signedPost("connection-attempts/redeem", Map.of("code", code), JsonNode.class);
        String org = data.path("org_id").asString("");
        String token = data.path("credential").asString("");
        if (!data.path("org_id").isString() || !identifier(org) || !data.path("credential").isString() || token.isBlank()
                || !data.path("expires_in").isIntegralNumber() || data.path("expires_in").asLong(-1) != 600) throw invalid();
        return new Stage(org, uuid(data, "attempt_id"), token);
    }

    public void verify(UUID attempt, String token) throws SottoClient.Failure {
        client.signedPost("connection-attempts/" + attempt + "/verify", Map.of("credential", token), Void.class);
    }

    public UUID confirm(UUID attempt, String token) throws SottoClient.Failure {
        var data = client.signedPost("connection-attempts/" + attempt + "/confirm", Map.of("credential", token), JsonNode.class);
        if (!attempt.equals(uuid(data, "attempt_id"))) throw invalid();
        return uuid(data, "connection_id");
    }

    public enum Lifecycle { CONNECTED, DISCONNECTED, DELETION_PENDING, PURGED }

    public Lifecycle lifecycle(String org) throws SottoClient.Failure {
        if (!identifier(org)) throw new IllegalArgumentException("Invalid organisation identifier");
        var data = client.signedGet("orgs/" + org + "/connection-status", JsonNode.class);
        return switch (data.path("status").asString("")) {
            case "connected" -> Lifecycle.CONNECTED;
            case "disconnected" -> Lifecycle.DISCONNECTED;
            case "deletion_pending" -> Lifecycle.DELETION_PENDING;
            case "purged" -> Lifecycle.PURGED;
            default -> throw invalid();
        };
    }

    public enum Role {
        OWNER, ADMIN, MEMBER;

        public boolean isAdminOrOwner() { return this == OWNER || this == ADMIN; }
    }

    public record Readiness(boolean member, boolean grantPresent, boolean reviewerAvailable) {}

    public record Eligibility(boolean submit, boolean review, boolean readHistory, boolean withdrawOwn,
                              boolean publish, boolean relabel, boolean unpublish) {
        public Eligibility(boolean submit, boolean review, boolean readHistory, boolean withdrawOwn) {
            this(submit, review, readHistory, withdrawOwn, false, false, false);
        }
    }

    public Eligibility eligibility(String org, String token, String user) throws SottoClient.Failure {
        if (!identifier(user)) throw new IllegalArgumentException("Invalid user identifier");
        var credential = new SottoClient.OrganisationCredential(org, token);
        var data = client.scopedGet(credential, "members/" + user + "/eligibility", JsonNode.class);
        return new Eligibility(fact(data, "submit"), fact(data, "review"), fact(data, "read_history"),
                fact(data, "withdraw_own"), explicitlyAllowed(data, "publish"), explicitlyAllowed(data, "relabel"),
                explicitlyAllowed(data, "unpublish"));
    }

    public enum ReviewerThreshold { SUFFICIENT, INSUFFICIENT, TEMPORARILY_UNKNOWN }

    public ReviewerThreshold reviewerThreshold(String org, String token, String environment, String requester,
                                               int threshold, List<String> candidateIds) throws SottoClient.Failure {
        if (!identifier(environment) || !identifier(requester) || threshold < 1 || threshold > 10) {
            throw new IllegalArgumentException("Invalid reviewer threshold request");
        }
        if (candidateIds != null && (candidateIds.size() > 50
                || candidateIds.stream().anyMatch(id -> id == null || id.isEmpty() || id.indexOf(0) >= 0))) {
            throw new IllegalArgumentException("Invalid reviewer candidate IDs");
        }
        var credential = new SottoClient.OrganisationCredential(org, token);
        var payload = candidateIds == null ? Map.of("threshold", threshold)
                : Map.of("threshold", threshold, "candidate_ids", List.copyOf(candidateIds));
        JsonNode data;
        try {
            data = client.scopedPost(credential, "environments/" + environment + "/members/" + requester
                    + "/reviewer-threshold", payload, JsonNode.class);
        } catch (SottoClient.Failure failure) {
            if (failure.kind() == SottoClient.Kind.NOT_FOUND
                    && (failure.code() == null || "not_found".equals(failure.code()))) {
                return ReviewerThreshold.TEMPORARILY_UNKNOWN;
            }
            throw failure;
        }
        return switch (data.path("status").asString("")) {
            case "sufficient" -> ReviewerThreshold.SUFFICIENT;
            case "insufficient" -> ReviewerThreshold.INSUFFICIENT;
            case "temporarily_unknown" -> ReviewerThreshold.TEMPORARILY_UNKNOWN;
            default -> throw invalid();
        };
    }

    public record InventoryGrant(String recipient, long generation, long revision) {}
    public record InventoryPage(UUID snapshot, List<InventoryGrant> grants, String next) {}

    public InventoryPage inventoryPage(String org, String token, String environment, UUID campaign, String owner,
            String authorisation, UUID snapshot, String after) throws SottoClient.Failure {
        if (!identifier(environment) || !identifier(owner) || authorisation == null
                || !authorisation.matches("[A-Za-z0-9_-]{43}")
                || (snapshot == null) != (after == null)
                || after != null && !after.matches("[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("Invalid grant inventory request");
        }
        var credential = new SottoClient.OrganisationCredential(org, token);
        String route = "environments/" + environment + "/grant-inventory?limit=100&campaign_id=" + campaign
                + "&expected_owner_id=" + owner;
        if (snapshot != null) route += "&snapshot=" + snapshot + "&after=" + after;
        var data = client.inventoryGet(credential, route, authorisation);
        UUID current = uuid(data, "snapshot");
        if (snapshot != null && !snapshot.equals(current)) throw invalid();
        var items = data.path("items");
        if (!items.isArray() || items.size() > 100) throw invalid();
        var grants = new java.util.ArrayList<InventoryGrant>();
        for (var item : items) {
            var recipient = item.path("recipient_id");
            var generation = item.path("grant_generation");
            var revision = item.path("grant_revision");
            if (!environment.equals(item.path("environment_id").asString("")) || !recipient.isString()
                    || !identifier(recipient.asString()) || !generation.isIntegralNumber() || generation.asLong(-1) < 1
                    || !revision.isIntegralNumber() || revision.asLong(-1) < 1) throw invalid();
            grants.add(new InventoryGrant(recipient.asString(), generation.asLong(), revision.asLong()));
        }
        var next = data.path("next");
        if (!next.isNull() && (!next.isString() || !next.asString().matches("[A-Za-z0-9_-]{43}") || grants.isEmpty())) {
            throw invalid();
        }
        return new InventoryPage(current, List.copyOf(grants), next.isNull() ? null : next.asString());
    }

    public record InventoryObservation(boolean present, Long generation, Long revision) {}

    public InventoryObservation grantInventoryObservation(String org, String token, String environment,
            String user) throws SottoClient.Failure {
        if (!identifier(environment) || !identifier(user)) throw new IllegalArgumentException("Invalid grant target");
        var credential = new SottoClient.OrganisationCredential(org, token);
        var data = client.scopedGet(credential, "environments/" + environment + "/members/" + user
                + "/grant-inventory-observation", JsonNode.class);
        var generation = data.path("grant_generation");
        var revision = data.path("grant_revision");
        return switch (data.path("status").asString("")) {
            case "present" -> {
                if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.asLong(-1) < 1
                        || !revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong(-1) < 1) {
                    throw invalid();
                }
                yield new InventoryObservation(true, generation.asLong(), revision.asLong());
            }
            case "absent" -> {
                if (!generation.isNull() || !revision.isNull()) throw invalid();
                yield new InventoryObservation(false, null, null);
            }
            default -> throw invalid();
        };
    }

    public enum GrantStatus { GRANTED, ABSENT, REQUESTER_LEFT }

    public GrantStatus grantStatus(String org, String token, String environment, String user) throws SottoClient.Failure {
        if (!identifier(environment) || !identifier(user)) throw new IllegalArgumentException("Invalid grant target");
        var credential = new SottoClient.OrganisationCredential(org, token);
        var data = client.scopedGet(credential, "environments/" + environment + "/members/" + user + "/grant-status", JsonNode.class);
        boolean member = fact(data, "member");
        boolean granted = fact(data, "grant_present");
        if (!member && granted) throw invalid();
        if (!member) return GrantStatus.REQUESTER_LEFT;
        return granted ? GrantStatus.GRANTED : GrantStatus.ABSENT;
    }

    public enum DeadlineStatus { PERMANENT, SCHEDULED, OVERDUE, REMOVED, UNAVAILABLE }

    public record DeadlineObservation(DeadlineStatus status, Long generation, Instant deadlineAt, boolean supported, Long deadlineRevision) {
        public DeadlineObservation(DeadlineStatus status, Long generation, Instant deadlineAt, boolean supported) {
            this(status, generation, deadlineAt, supported, null);
        }
        public DeadlineObservation(DeadlineStatus status, Long generation) {
            this(status, generation, null, false);
        }
    }

    public DeadlineObservation grantDeadlineStatus(String org, String token, String environment, String user,
                                                    Long trackedGeneration) throws SottoClient.Failure {
        if (!identifier(environment) || !identifier(user) || (trackedGeneration != null && trackedGeneration <= 0))
            throw new IllegalArgumentException("Invalid grant deadline target");
        var credential = new SottoClient.OrganisationCredential(org, token);
        String route = "environments/" + environment + "/members/" + user
                + "/grant-deadline-status?include_deadline=true";
        if (trackedGeneration != null) route += "&grant_generation=" + trackedGeneration;
        route += "&include_revision=true";
        JsonNode data;
        try {
            data = client.scopedGet(credential, route, JsonNode.class);
        } catch (SottoClient.Failure failure) {
            if (failure.kind() == SottoClient.Kind.NOT_FOUND
                    && (failure.code() == null || "not_found".equals(failure.code()))) {
                return new DeadlineObservation(DeadlineStatus.UNAVAILABLE, null);
            }
            throw failure;
        }
        var status = switch (data.path("status").asString("")) {
            case "permanent" -> DeadlineStatus.PERMANENT;
            case "scheduled" -> DeadlineStatus.SCHEDULED;
            case "overdue" -> DeadlineStatus.OVERDUE;
            case "removed" -> DeadlineStatus.REMOVED;
            case "unavailable" -> DeadlineStatus.UNAVAILABLE;
            default -> throw invalid();
        };
        var generation = data.path("grant_generation");
        boolean supported = data.has("deadline_at");
        Instant deadline = readDeadline(data.path("deadline_at"));
        boolean dated = status == DeadlineStatus.SCHEDULED || status == DeadlineStatus.OVERDUE || status == DeadlineStatus.REMOVED;
        if (supported && dated != (deadline != null)) throw invalid();
        if (generation.isNull() && status == DeadlineStatus.UNAVAILABLE && deadline == null)
            return new DeadlineObservation(status, null, null, supported);
        long value = generation.asLong(-1);
        if (!generation.isIntegralNumber() || !generation.canConvertToLong() || value <= 0
                || (trackedGeneration != null && value != trackedGeneration)) throw invalid();
        var revision = data.path("deadline_revision");
        Long deadlineRevision = null;
        if (!revision.isMissingNode() && !revision.isNull()) {
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong(-1) < 0) throw invalid();
            deadlineRevision = revision.asLong();
        }
        return new DeadlineObservation(status, value, deadline, supported, deadlineRevision);
    }

    private static Instant readDeadline(JsonNode deadline) throws SottoClient.Failure {
        if (deadline.isMissingNode() || deadline.isNull()) return null;
        if (!deadline.isString()) throw invalid();
        String value = deadline.asString("");
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?([Zz]|[+-][0-9]{2}:[0-9]{2})"))
            throw invalid();
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException failure) {
            throw invalid();
        }
    }

    /** Freshly verified for one request. The scoped credential stays inside this adapter. */
    public final class Membership {
        private final SottoClient.OrganisationCredential credential;
        private final Role role;

        private Membership(SottoClient.OrganisationCredential credential, Role role) {
            this.credential = credential;
            this.role = role;
        }

        public Role role() { return role; }

        public boolean ownsEnvironment(String environment) throws SottoClient.Failure {
            if (!identifier(environment)) throw new IllegalArgumentException("Invalid environment identifier");
            JsonNode data;
            try {
                data = client.scopedGet(credential, "environments/" + environment, JsonNode.class);
            } catch (SottoClient.Failure failure) {
                if (failure.kind() == SottoClient.Kind.NOT_FOUND && "not_found".equals(failure.code())) return false;
                throw failure;
            }
            var belongs = data.path("environment_belongs");
            if (!belongs.isBoolean() || !belongs.asBoolean()) throw invalid();
            return true;
        }
    }

    public Optional<Readiness> readiness(String org, String token, String user, String environment) throws SottoClient.Failure {
        if (!identifier(user) || !identifier(environment)) throw new IllegalArgumentException("Invalid readiness target");
        var credential = new SottoClient.OrganisationCredential(org, token);
        JsonNode data;
        try {
            data = client.scopedGet(credential, "environments/" + environment + "/members/" + user + "/readiness", JsonNode.class);
        } catch (SottoClient.Failure failure) {
            if (failure.kind() == SottoClient.Kind.NOT_FOUND && "not_found".equals(failure.code())) return Optional.empty();
            throw failure;
        }
        if (!fact(data, "environment_belongs")) throw invalid();
        return Optional.of(new Readiness(fact(data, "member"), fact(data, "grant_present"), fact(data, "reviewer_available")));
    }

    public Optional<Membership> membership(String org, String token, String user) throws SottoClient.Failure {
        if (!identifier(user)) throw new IllegalArgumentException("Invalid user identifier");
        var credential = new SottoClient.OrganisationCredential(org, token);
        var data = client.scopedGet(credential, "members/" + user, JsonNode.class);
        var role = data.path("role");
        if (role.isNull()) return Optional.empty();
        Role current = switch (role.asString("")) {
            case "owner" -> Role.OWNER;
            case "admin" -> Role.ADMIN;
            case "member" -> Role.MEMBER;
            default -> throw invalid();
        };
        return Optional.of(new Membership(credential, current));
    }

    public static boolean identifier(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static boolean explicitlyAllowed(JsonNode data, String field) {
        var value = data.path(field);
        return value.isBoolean() && value.asBoolean();
    }

    private static boolean fact(JsonNode data, String field) throws SottoClient.Failure {
        var value = data.path(field);
        if (!value.isBoolean()) throw invalid();
        return value.asBoolean();
    }

    private static UUID uuid(JsonNode data, String field) throws SottoClient.Failure {
        String raw = data.path(field).asString("");
        try {
            UUID parsed = UUID.fromString(raw);
            if (parsed.toString().equals(raw)) return parsed;
        } catch (IllegalArgumentException ignored) {
            // An invalid receipt cannot activate the staged credential.
        }
        throw invalid();
    }

    private static SottoClient.Failure invalid() {
        return new SottoClient.Failure(SottoClient.Kind.INVALID_RESPONSE, 0, null);
    }
}
