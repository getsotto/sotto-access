package uk.co.getsotto.access.sotto;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.nimbusds.jose.jwk.ECKey;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.identity.SottoRegistration;

/** Backend transport for the pinned v1 contract. Route adapters live in this package. */
@Component
@ConditionalOnProperty(name = "access.sotto.enabled", havingValue = "true")
public final class SottoClient {
    private static final String WORKFLOW_INTROSPECT_PATH = "/integrations/access/workflow/v1/introspect";

    private final URI base;
    private final HttpClient http;
    private final ECKey key;
    private final JsonMapper json;

    SottoClient(SottoRegistration registration, HttpClient http, ECKey key, JsonMapper json) {
        this.base = registration.issuer().resolve("/integrations/access/v1/");
        this.http = http;
        this.key = key;
        this.json = json;
    }

    <T> T signedGet(String route, Class<T> type) throws Failure {
        return exchange(signedRequest(base.resolve(checkedRoute(route)), null), type);
    }

    <T> T signedPost(String route, Object payload, Class<T> type) throws Failure {
        return exchange(signedRequest(base.resolve(checkedRoute(route)), json.writeValueAsBytes(payload)), type);
    }

    JsonNode workflowIntrospect(String token) throws Failure {
        var request = signedRequest(base.resolve(WORKFLOW_INTROSPECT_PATH),
                json.writeValueAsBytes(Map.of("token", token)));
        return exchange(request, JsonNode.class);
    }

    <T> T scopedGet(OrganisationCredential credential, String route, Class<T> type) throws Failure {
        return exchange(scopedRequest(credential, route).GET().build(), type);
    }

    <T> T scopedPost(OrganisationCredential credential, String route, Object payload, Class<T> type) throws Failure {
        var request = scopedRequest(credential, route).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
        return exchange(request, type);
    }

    JsonNode inventoryGet(OrganisationCredential credential, String route, String inventoryToken) throws Failure {
        var request = scopedRequest(credential, route).header("X-Sotto-Inventory-Token", inventoryToken).GET().build();
        return exchange(request, JsonNode.class);
    }

    private HttpRequest.Builder scopedRequest(OrganisationCredential credential, String route) {
        return request(base.resolve(checkedRoute("orgs/" + credential.orgId + "/" + checkedRoute(route))))
                .header("Authorization", "Bearer " + credential.token);
    }

    private HttpRequest signedRequest(URI target, byte[] body) {
        var request = request(target);
        String method = body == null ? "GET" : "POST";
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            DeploymentProof.sign(key, method, target, body, Instant.now()).addTo(request);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not sign the Sotto request", failure);
        }
        return request.build();
    }

    private HttpRequest.Builder request(URI target) {
        return HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
    }

    private static String checkedRoute(String route) {
        URI relative = URI.create(route);
        // All v1 path parameters use Sotto's opaque ID alphabet. A caller cannot switch origins
        // or escape the organisation prefix, even through an encoded path separator.
        if (relative.isAbsolute() || relative.getRawAuthority() != null || relative.getRawFragment() != null
                || !relative.getRawPath().matches("[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*")) {
            throw new IllegalArgumentException("Expected a relative Sotto API route");
        }
        return route;
    }

    private HttpResponse<byte[]> sendWithBodyDeadline(HttpRequest request) throws Failure {
        // The request timeout alone can leave a body read pending after the response headers arrive.
        long timeoutMillis = request.timeout().orElseThrow().toMillis();
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return pending.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new Failure(Kind.TIMEOUT, 0, null);
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new Failure(Kind.INTERRUPTED, 0, null);
        } catch (ExecutionException failed) {
            var kind = failed.getCause() instanceof HttpTimeoutException ? Kind.TIMEOUT : Kind.UNAVAILABLE;
            throw new Failure(kind, 0, null);
        } catch (CancellationException cancelled) {
            throw new Failure(Kind.UNAVAILABLE, 0, null);
        }
    }

    private <T> T exchange(HttpRequest request, Class<T> type) throws Failure {
        return decode(sendWithBodyDeadline(request), type);
    }

    private <T> T decode(HttpResponse<byte[]> response, Class<T> type) throws Failure {
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            Kind kind = switch (status) {
                case 401 -> Kind.UNAUTHENTICATED;
                case 403 -> Kind.FORBIDDEN;
                case 404 -> Kind.NOT_FOUND;
                case 409 -> Kind.CONFLICT;
                case 429 -> Kind.RATE_LIMITED;
                default -> status >= 500 ? Kind.UNAVAILABLE : Kind.UNEXPECTED;
            };
            String code = response.headers().firstValue("X-Sotto-Error-Code")
                    .filter(value -> value.matches("[a-z0-9_]{1,80}")).orElse(null);
            throw new Failure(kind, status, code);
        }
        if (status != (type == Void.class ? 204 : 200)) throw new Failure(Kind.INVALID_RESPONSE, status, null);
        if (type == Void.class) return null;
        try {
            T result = json.readValue(response.body(), type);
            if (result != null) return result;
        } catch (tools.jackson.core.JacksonException malformed) {
            // Upstream bodies can contain credentials. Keep parser excerpts out of exceptions.
        }
        throw new Failure(Kind.INVALID_RESPONSE, status, null);
    }

    record OrganisationCredential(String orgId, String token) {
        OrganisationCredential {
            if (orgId == null || !orgId.matches("[A-Za-z0-9_-]{1,128}") || token == null || token.isBlank()) {
                throw new IllegalArgumentException("Invalid scoped Sotto credential");
            }
        }

        @Override
        public String toString() { return "OrganisationCredential[redacted]"; }
    }

    public enum Kind { UNAUTHENTICATED, FORBIDDEN, NOT_FOUND, CONFLICT, RATE_LIMITED, TIMEOUT, UNAVAILABLE,
        INTERRUPTED, INVALID_RESPONSE, UNEXPECTED }

    public static final class Failure extends Exception {
        private final Kind kind;
        private final int status;
        private final String code;

        Failure(Kind kind, int status, String code) {
            super("Sotto request failed (" + kind + ")");
            this.kind = kind;
            this.status = status;
            this.code = code;
        }

        public Kind kind() { return kind; }
        public int status() { return status; }
        public String code() { return code; }
    }
}
