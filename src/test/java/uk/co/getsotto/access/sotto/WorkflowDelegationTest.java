package uk.co.getsotto.access.sotto;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.identity.SottoRegistration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorkflowDelegationTest {
    private static final String ISSUER = "https://sotto.test/integrations/access/oidc";
    private static final String TOKEN = "opaque-workflow-token";

    private final HttpClient http = mock(HttpClient.class);
    private final JsonMapper json = new JsonMapper();
    private WorkflowDelegation delegation;

    @BeforeEach
    void configure() throws Exception {
        var registration = new SottoRegistration(URI.create(ISSUER),
                URI.create("https://access.test/login/oauth2/code/sotto"), "registered-access",
                Path.of("private"), Path.of("public"));
        var key = new ECKeyGenerator(Curve.P_256).algorithm(JWSAlgorithm.ES256).keyID(registration.clientId()).generate();
        delegation = new WorkflowDelegation(new SottoClient(registration, http, key, json), registration);
    }

    @Test
    void introspectsEachCallUsingAFreshBodySignedPostToTheFixedRoute() throws Exception {
        respond(200, activeClaims());
        assertThat(delegation.authenticate(TOKEN)).isEqualTo(new SottoIdentity(ISSUER, "alice"));
        respond(200, "{\"active\":false}");
        assertThatThrownBy(() -> delegation.authenticate(TOKEN)).isInstanceOf(WorkflowDelegation.Invalid.class);

        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(2)).sendAsync(requests.capture(), any());
        var first = requests.getAllValues().getFirst();
        assertThat(first.uri()).isEqualTo(URI.create("https://sotto.test/integrations/access/workflow/v1/introspect"));
        assertThat(first.method()).isEqualTo("POST");
        var headers = first.headers();
        assertThat(headers.firstValue("Authorization")).isEmpty();
        assertThat(headers.firstValue("Signature")).isPresent();
        assertThat(headers.firstValue("Signature-Input").orElseThrow())
                .contains("\"@method\"", "\"@target-uri\"", "\"content-digest\"")
                .isNotEqualTo(requests.getValue().headers().firstValue("Signature-Input").orElseThrow());
        byte[] body = ("{\"token\":\"" + TOKEN + "\"}").getBytes(StandardCharsets.UTF_8);
        var digest = MessageDigest.getInstance("SHA-256").digest(body);
        assertThat(headers.firstValue("Content-Digest"))
                .contains("sha-256=:" + Base64.getEncoder().encodeToString(digest) + ":");
    }

    @ParameterizedTest
    @CsvSource({
        "scope, '\"workflow:read workflow:write\"'",
        "iss, '\"https://other.test/integrations/access/oidc\"'",
        "aud, '[\"registered-access\"]'",
        "client_id, '\"registered-access\"'",
        "version, 1.0",
        "sub, '\" \"'",
        "exp, 1",
        "exp, 9999999999.5",
        "exp, '\"9999999999\"'",
        "exp, 9223372036854775808"
    })
    void rejectsInvalidClaims(String field, String replacement) throws Exception {
        var object = (ObjectNode) json.readTree(activeClaims());
        object.set(field, json.readTree(replacement));
        respond(200, json.writeValueAsString(object));
        assertThatThrownBy(() -> delegation.authenticate(TOKEN)).isInstanceOf(WorkflowDelegation.Invalid.class);
    }

    @Test
    void readAndActionAuthorityAreSeparate() throws Exception {
        respond(200, activeClaims());
        assertThatThrownBy(() -> delegation.authenticateForAction(TOKEN)).isInstanceOf(WorkflowDelegation.Invalid.class);

        var action = (ObjectNode) json.readTree(activeClaims());
        action.put("scope", "workflow:act");
        respond(200, json.writeValueAsString(action));
        assertThat(delegation.authenticateForAction(TOKEN)).isEqualTo(new SottoIdentity(ISSUER, "alice"));
        assertThatThrownBy(() -> delegation.authenticate(TOKEN)).isInstanceOf(WorkflowDelegation.Invalid.class);
    }

    @Test
    void rejectsMissingTokensWithoutContactingSotto() {
        assertThatThrownBy(() -> delegation.authenticate(null)).isInstanceOf(WorkflowDelegation.Invalid.class);
        assertThatThrownBy(() -> delegation.authenticate(" ")).isInstanceOf(WorkflowDelegation.Invalid.class);
        verifyNoInteractions(http);
    }

    @Test
    void reportsTransportAndIssuerFailuresWithoutExposingAuthenticationDetails() throws Exception {
        respond(503, TOKEN);
        assertUnavailable();
        respond(401, TOKEN);
        assertUnavailable();
        respond(200, TOKEN);
        assertUnavailable();
        respond(200, "{\"active\":\"true\"}");
        assertUnavailable();
        when(http.<byte[]>sendAsync(any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new HttpTimeoutException(TOKEN)));
        assertUnavailable();
    }

    @Test
    void timesOutWhenTheIssuerSendsHeadersButStallsTheBody() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        var finishBody = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                bodyStarted.countDown();
                finishBody.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var loopback = HttpClient.newHttpClient(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var exchange = new AtomicReference<CompletableFuture<HttpResponse<byte[]>>>();
            when(http.<byte[]>sendAsync(any(), any())).thenAnswer(call -> {
                HttpRequest signed = call.getArgument(0);
                var timeout = signed.timeout().orElseThrow();
                assertThat(timeout).isEqualTo(Duration.ofSeconds(10));
                var request = HttpRequest.newBuilder(uri).timeout(timeout)
                        .POST(signed.bodyPublisher().orElseThrow()).build();
                var pending = loopback.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                exchange.set(pending);
                return pending;
            });
            var attempt = executor.submit(() -> delegation.authenticate(TOKEN));
            try {
                assertThat(bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> attempt.get(12, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(WorkflowDelegation.Unavailable.class);
                assertThat(exchange.get().isCompletedExceptionally()).isTrue();
            } finally {
                finishBody.countDown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancelsIntrospectionAndPreservesTheInterruptFlag() throws Exception {
        var pending = new CompletableFuture<HttpResponse<byte[]>>();
        var caller = new CompletableFuture<Thread>();
        when(http.<byte[]>sendAsync(any(), any())).thenAnswer(call -> {
            caller.complete(Thread.currentThread());
            return pending;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempt = executor.submit(() -> {
                assertUnavailable();
                return Thread.currentThread().isInterrupted();
            });
            try {
                caller.get(5, TimeUnit.SECONDS).interrupt();
                assertThat(attempt.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pending.isCancelled()).isTrue();
            } finally {
                pending.cancel(true);
            }
        }
    }

    private void assertUnavailable() {
        assertThatThrownBy(() -> delegation.authenticate(TOKEN))
                .isInstanceOf(WorkflowDelegation.Unavailable.class)
                .hasNoCause()
                .hasMessageNotContaining(TOKEN);
    }

    private String activeClaims() {
        return """
                {"active":true,"iss":"%s","aud":"registered-access","client_id":"sotto-access-cli",
                 "scope":"workflow:read","sub":"alice","version":1,"exp":%d}
                """.formatted(ISSUER, Instant.now().plusSeconds(120).getEpochSecond());
    }

    private void respond(int status, String body) {
        var response = reply(status, body);
        when(http.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(response));
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<byte[]> reply(int status, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (name, value) -> true));
        return response;
    }
}
