package uk.co.getsotto.access.sotto;

import java.time.Instant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.identity.SottoRegistration;

@Component
@ConditionalOnProperty(name = {"access.workflow-api.enabled", "access.connections.enabled"}, havingValue = "true")
public final class WorkflowDelegation {
    private static final String CLIENT_ID = "sotto-access-cli";
    private static final String READ_SCOPE = "workflow:read";
    private static final String ACTION_SCOPE = "workflow:act";

    private final SottoClient client;
    private final String issuer;
    private final String audience;

    WorkflowDelegation(SottoClient client, SottoRegistration registration) {
        this.client = client;
        this.issuer = registration.issuer().toString();
        this.audience = registration.clientId();
    }

    public SottoIdentity authenticate(String token) {
        return authenticate(token, READ_SCOPE);
    }

    public SottoIdentity authenticateForAction(String token) {
        return authenticate(token, ACTION_SCOPE);
    }

    private SottoIdentity authenticate(String token, String expectedScope) {
        if (token == null || token.isBlank()) throw new Invalid();

        JsonNode claims;
        try {
            claims = client.workflowIntrospect(token);
        } catch (SottoClient.Failure | JacksonException | IllegalStateException failure) {
            throw new Unavailable();
        }

        var active = claims.path("active");
        if (!active.isBoolean()) throw new Unavailable();
        if (!active.asBoolean()) throw new Invalid();

        var subject = claims.path("sub");
        var expiry = claims.path("exp");
        if (!matches(claims.path("iss"), issuer) || !matches(claims.path("aud"), audience)
                || !matches(claims.path("client_id"), CLIENT_ID)
                || !isInteger(claims.path("version")) || claims.path("version").asLong() != 1
                || !subject.isString() || subject.asString().isBlank()
                || !isInteger(expiry) || expiry.asLong() <= Instant.now().getEpochSecond()) {
            throw new Invalid();
        }

        if (!matches(claims.path("scope"), expectedScope)) throw new Invalid();
        return new SottoIdentity(issuer, subject.asString());
    }

    private static boolean matches(JsonNode claim, String expected) {
        return claim.isString() && expected.equals(claim.asString());
    }

    private static boolean isInteger(JsonNode claim) {
        return claim.isIntegralNumber() && claim.canConvertToLong();
    }

    public static final class Invalid extends RuntimeException {
        public Invalid() {
            super("Invalid workflow delegation");
        }
    }

    public static final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("Workflow delegation introspection unavailable");
        }
    }
}
