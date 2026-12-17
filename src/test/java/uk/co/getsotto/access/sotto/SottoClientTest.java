package uk.co.getsotto.access.sotto;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.identity.SottoRegistration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SottoClientTest {
    private final HttpClient http = mock(HttpClient.class);
    private SottoClient client;
    private final SottoClient.OrganisationCredential credential =
            new SottoClient.OrganisationCredential("team-1", "sac_test");

    @BeforeEach
    void createClient() throws Exception {
        var config = new SottoRegistration(URI.create("https://sotto.test/integrations/access/oidc"),
                URI.create("https://access.test/login/oauth2/code/sotto"), "client", Path.of("priv"), Path.of("pub"));
        client = new SottoClient(config, http, new ECKeyGenerator(Curve.P_256).algorithm(JWSAlgorithm.ES256).keyID("client").generate(), new JsonMapper());
    }

    @SuppressWarnings("unchecked")
    private void respond(int status, String body, String code) throws Exception {
        HttpResponse<byte[]> reply = mock(HttpResponse.class);
        when(reply.statusCode()).thenReturn(status);
        when(reply.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(reply.headers()).thenReturn(HttpHeaders.of(code == null ? Map.of() : Map.of("X-Sotto-Error-Code", List.of(code)),
                (name, value) -> true));
        when(http.<byte[]>sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(reply));
    }

    record Outcome(String status) {}

    @Test
    void retriesSignTheSameTargetWithFreshProofAndNoCredential() throws Exception {
        respond(200, "{\"status\":\"purged\"}", null);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(client.signedGet("orgs/team-1/connection-status", Outcome.class).status()).isEqualTo("purged");
        }
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(2)).sendAsync(requests.capture(), any());
        var first = requests.getAllValues().getFirst();
        assertThat(first.uri().toString()).isEqualTo("https://sotto.test/integrations/access/v1/orgs/team-1/connection-status");
        assertThat(first.headers().firstValue("Content-Digest")).isEmpty();
        assertThat(first.headers().firstValue("Authorization")).isEmpty();
        assertThat(first.headers().firstValue("Signature-Input")).isPresent()
                .isNotEqualTo(requests.getValue().headers().firstValue("Signature-Input"));
    }

    @Test
    void grantInventoryObservationRequiresAnExplicitWellFormedVerdict() throws Exception {
        var api = new ConnectionApi(client);
        respond(200, """
                {"status":"present","grant_generation":42,"grant_revision":7}
                """, null);
        assertThat(api.grantInventoryObservation("team-1", "sac_test", "dev", "alice"))
                .isEqualTo(new ConnectionApi.InventoryObservation(true, 42L, 7L));

        respond(200, """
                {"status":"absent","grant_generation":null,"grant_revision":null}
                """, null);
        assertThat(api.grantInventoryObservation("team-1", "sac_test", "dev", "alice"))
                .isEqualTo(new ConnectionApi.InventoryObservation(false, null, null));

        respond(200, """
                {"status":"absent","grant_generation":null}
                """, null);
        assertThatThrownBy(() -> api.grantInventoryObservation("team-1", "sac_test", "dev", "alice"))
                .isInstanceOf(SottoClient.Failure.class);

        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(3)).sendAsync(requests.capture(), any());
        var request = requests.getValue();
        assertThat(request.method()).isEqualTo("GET");
        assertThat(request.uri().getPath()).endsWith("/environments/dev/members/alice/grant-inventory-observation");
        assertThat(request.headers().firstValue("Authorization")).contains("Bearer sac_test");
    }

    @Test
    void reviewerThresholdPreservesTheCandidateRestrictionInTheScopedPost() throws Exception {
        var api = new ConnectionApi(client);
        respond(200, "{\"status\":\"sufficient\"}", null);
        assertThat(api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, null))
                .isEqualTo(ConnectionApi.ReviewerThreshold.SUFFICIENT);
        respond(200, "{\"status\":\"insufficient\"}", null);
        assertThat(api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, List.of()))
                .isEqualTo(ConnectionApi.ReviewerThreshold.INSUFFICIENT);
        respond(200, "{\"status\":\"temporarily_unknown\"}", null);
        assertThat(api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, List.of("bob")))
                .isEqualTo(ConnectionApi.ReviewerThreshold.TEMPORARILY_UNKNOWN);

        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http, times(3)).sendAsync(requests.capture(), any());
        var mapper = new JsonMapper();
        var expected = List.of("{\"threshold\":2}", "{\"threshold\":2,\"candidate_ids\":[]}",
                "{\"threshold\":2,\"candidate_ids\":[\"bob\"]}");
        for (int i = 0; i < expected.size(); i++) {
            var request = requests.getAllValues().get(i);
            assertThat(request.uri().toString()).isEqualTo(
                    "https://sotto.test/integrations/access/v1/orgs/team-1/environments/dev/members/alice/reviewer-threshold");
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer sac_test");
            assertThat(request.headers().firstValue("Content-Type")).contains("application/json");
            assertThat(request.headers().firstValue("Signature-Input")).isEmpty();
            var body = HttpResponse.BodySubscribers.ofByteArray();
            request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
                    body.onSubscribe(subscription);
                }

                public void onNext(java.nio.ByteBuffer bytes) { body.onNext(List.of(bytes)); }
                public void onError(Throwable error) { body.onError(error); }
                public void onComplete() { body.onComplete(); }
            });
            assertThat(mapper.readTree(body.getBody().toCompletableFuture().get(1, TimeUnit.SECONDS)))
                    .isEqualTo(mapper.readTree(expected.get(i)));
        }
    }

    @Test
    void reviewerThresholdFailsClosedOnUnavailableOrInvalidResponses() throws Exception {
        var api = new ConnectionApi(client);
        respond(404, "", null);
        assertThat(api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, null))
                .isEqualTo(ConnectionApi.ReviewerThreshold.TEMPORARILY_UNKNOWN);
        respond(401, "", null);
        assertThatThrownBy(() -> api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, null))
                .isInstanceOfSatisfying(SottoClient.Failure.class,
                        failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.UNAUTHENTICATED));
        for (String invalid : List.of("{}", "{\"status\":true}", "{\"status\":\"unexpected\"}")) {
            respond(200, invalid, null);
            assertThatThrownBy(() -> api.reviewerThreshold("team-1", "sac_test", "dev", "alice", 2, null))
                    .isInstanceOfSatisfying(SottoClient.Failure.class,
                            failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.INVALID_RESPONSE));
        }
    }

    @Test
    void deadlineStatusLooksUpTheTrackedGrantWithinTheOrganisation() throws Exception {
        respond(200, """
                {"status":"removed","grant_generation":42}
                """, null);
        var status = new ConnectionApi(client).grantDeadlineStatus("team-1", "sac_test", "dev", "alice", 42L);
        assertThat(status).isEqualTo(new ConnectionApi.DeadlineObservation(ConnectionApi.DeadlineStatus.REMOVED, 42L));
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().getPath())
                .isEqualTo("/integrations/access/v1/orgs/team-1/environments/dev/members/alice/grant-deadline-status");
        assertThat(request.getValue().uri().getQuery()).isEqualTo("include_deadline=true&grant_generation=42&include_revision=true");
        assertThat(request.getValue().headers().firstValue("Authorization")).contains("Bearer sac_test");
    }

    @Test
    void deadlineSupportRequiresTheFieldAndAcceptsAnExplicitNull() throws Exception {
        respond(200, """
                {"status":"unavailable","grant_generation":null,"deadline_at":null}
                """, null);
        var status = new ConnectionApi(client).grantDeadlineStatus("team-1", "sac_test", "dev", "alice", null);
        assertThat(status.supported()).isTrue();
        assertThat(status.deadlineAt()).isNull();
    }

    @Test
    void deadlineStatusReadsTheExactInstant() throws Exception {
        respond(200, """
                {"status":"scheduled","grant_generation":42,"deadline_revision":0,"deadline_at":"2090-02-02T01:00:00.123456789+01:00"}
                """, null);
        var status = new ConnectionApi(client).grantDeadlineStatus("team-1", "sac_test", "dev", "alice", null);
        assertThat(status.deadlineRevision()).isZero();
        assertThat(status.deadlineAt()).isEqualTo(java.time.Instant.parse("2090-02-02T00:00:00.123456789Z"));
    }

    @Test
    void deadlineStatusRejectsAReceiptForAReplacementGrant() throws Exception {
        respond(200, """
                {"status":"removed","grant_generation":43}
                """, null);
        assertThatThrownBy(() -> new ConnectionApi(client).grantDeadlineStatus("team-1", "sac_test", "dev", "alice", 42L))
                .isInstanceOf(SottoClient.Failure.class);
    }

    @Test
    void scopedReadsKeepCredentialsOnTheRegisteredOrganisation() throws Exception {
        respond(404, "private body", "not_found");
        assertThatThrownBy(() -> client.scopedGet(credential, "members/alice", Outcome.class))
                .isInstanceOfSatisfying(SottoClient.Failure.class, f -> {
                    assertThat(f.kind()).isEqualTo(SottoClient.Kind.NOT_FOUND);
                    assertThat(f.status()).isEqualTo(404);
                    assertThat(f.code()).isEqualTo("not_found");
                });
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().getPath()).isEqualTo("/integrations/access/v1/orgs/team-1/members/alice");
        assertThat(request.getValue().headers().firstValue("Authorization")).contains("Bearer sac_test");
        assertThat(request.getValue().headers().firstValue("Cookie")).isEmpty();
        for (String route : List.of("../team-2", "/orgs/team-2", "//other.test", "https://other.test", "%2e%2e/team-2")) {
            assertThatThrownBy(() -> client.scopedGet(credential, route, Outcome.class))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoMoreInteractions(http);
    }

    @Test
    void acceptsOnlyTheContractVerificationAndConfirmationResponses() throws Exception {
        var api = new ConnectionApi(client);
        var attempt = java.util.UUID.randomUUID();
        respond(202, "", null);
        assertThatThrownBy(() -> api.verify(attempt, "test")).isInstanceOf(SottoClient.Failure.class);
        respond(204, "", null);
        api.verify(attempt, "test");
        respond(200, "{\"attempt_id\":\"" + java.util.UUID.randomUUID() + "\",\"connection_id\":\"" + attempt + "\"}", null);
        assertThatThrownBy(() -> api.confirm(attempt, "test")).isInstanceOf(SottoClient.Failure.class);
        respond(200, "{}", null);
        assertThatThrownBy(() -> api.membership("team", "test", "alice")).isInstanceOf(SottoClient.Failure.class);
        respond(200, "{\"role\":null}", null);
        assertThat(api.membership("team", "test", "alice")).isEmpty();
    }

    @Test
    void distinguishesForeignEnvironmentsFromUnavailableOwnershipMetadata() throws Exception {
        respond(200, "{\"role\":\"admin\"}", null);
        var member = new ConnectionApi(client).membership("team", "test", "alice").orElseThrow();
        assertThat(member.role()).isEqualTo(ConnectionApi.Role.ADMIN);
        respond(200, "{\"environment_belongs\":true}", null);
        assertThat(member.ownsEnvironment("env")).isTrue();
        respond(404, "", "not_found");
        assertThat(member.ownsEnvironment("env")).isFalse();
        respond(404, "", null);
        assertThatThrownBy(() -> member.ownsEnvironment("env")).isInstanceOf(SottoClient.Failure.class);
        respond(200, "{\"environment_belongs\":\"true\"}", null);
        assertThatThrownBy(() -> member.ownsEnvironment("env")).isInstanceOf(SottoClient.Failure.class);
    }

    @Test
    void readsOnlyAnOrganisationScopedBooleanEligibilityDecision() throws Exception {
        var api = new ConnectionApi(client);
        String export = """
                {"submit":false,"review":false,"read_history":true,"withdraw_own":true}
                """;
        respond(200, export, null);
        assertThat(api.eligibility("team", "test", "alice")).isEqualTo(new ConnectionApi.Eligibility(false, false, true, true));
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().getPath()).isEqualTo("/integrations/access/v1/orgs/team/members/alice/eligibility");
        assertThat(request.getValue().headers().firstValue("Authorization")).contains("Bearer test");
        assertThat(request.getValue().headers().firstValue("Cookie")).isEmpty();
        for (String invalid : List.of(export.replace("false", "\"false\""), export.replace(",\"read_history\":true", ""))) {
            respond(200, invalid, null);
            assertThatThrownBy(() -> api.eligibility("team", "test", "alice")).isInstanceOfSatisfying(SottoClient.Failure.class,
                    failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.INVALID_RESPONSE));
        }
        respond(503, "", "unavailable");
        assertThatThrownBy(() -> api.eligibility("team", "test", "alice")).isInstanceOfSatisfying(SottoClient.Failure.class,
                failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.UNAVAILABLE));
    }

    @Test
    void permitsOnlyExplicitBooleanCatalogueDecisions() throws Exception {
        var api = new ConnectionApi(client);
        respond(200, """
                {"submit":true,"review":true,"read_history":true,"withdraw_own":true,
                 "publish":true,"relabel":"true","unpublish":true}
                """, null);
        var decision = api.eligibility("team", "test", "alice");
        assertThat(decision.publish()).isTrue();
        assertThat(decision.relabel()).isFalse();
        assertThat(decision.unpublish()).isTrue();
    }

    @Test
    void bindsReadinessToTheMemberAndRequiresEveryFact() throws Exception {
        var api = new ConnectionApi(client);
        String ready = "{\"environment_belongs\":true,\"member\":true,\"grant_present\":false,\"reviewer_available\":false}";
        respond(200, ready, null);
        assertThat(api.readiness("team", "test", "alice", "env")).contains(new ConnectionApi.Readiness(true, false, false));
        var requests = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(requests.capture(), any());
        assertThat(requests.getValue().uri().getPath()).isEqualTo("/integrations/access/v1/orgs/team/environments/env/members/alice/readiness");
        assertThat(requests.getValue().headers().firstValue("Authorization")).contains("Bearer test");
        for (String invalid : List.of(ready.replace("true", "false"), ready.replace("false", "\"false\""),
                ready.replace(",\"reviewer_available\":false", ""))) {
            respond(200, invalid, null);
            assertThatThrownBy(() -> api.readiness("team", "test", "alice", "env")).isInstanceOf(SottoClient.Failure.class);
        }
        respond(404, "", "not_found");
        assertThat(api.readiness("team", "test", "alice", "env")).isEmpty();
        respond(404, "", null);
        assertThatThrownBy(() -> api.readiness("team", "test", "alice", "env")).isInstanceOf(SottoClient.Failure.class);
        when(http.<byte[]>sendAsync(any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new HttpTimeoutException("timeout")));
        assertThatThrownBy(() -> api.readiness("team", "test", "alice", "env")).isInstanceOfSatisfying(SottoClient.Failure.class,
                f -> assertThat(f.kind()).isEqualTo(SottoClient.Kind.TIMEOUT));
    }

    @Test
    void requiresExplicitMembershipAndGrantFactsForBackgroundChecks() throws Exception {
        var api = new ConnectionApi(client);
        var granted = "{\"member\":true,\"grant_present\":true}";
        respond(200, granted, null);
        assertThat(api.grantStatus("team", "test", "env", "alice")).isEqualTo(ConnectionApi.GrantStatus.GRANTED);
        var request = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).sendAsync(request.capture(), any());
        assertThat(request.getValue().uri().getPath())
                .isEqualTo("/integrations/access/v1/orgs/team/environments/env/members/alice/grant-status");
        respond(200, "{\"member\":true,\"grant_present\":false}", null);
        assertThat(api.grantStatus("team", "test", "env", "alice")).isEqualTo(ConnectionApi.GrantStatus.ABSENT);
        respond(200, "{\"member\":false,\"grant_present\":false}", null);
        assertThat(api.grantStatus("team", "test", "env", "alice")).isEqualTo(ConnectionApi.GrantStatus.REQUESTER_LEFT);
        for (String unknown : List.of("{}", "{\"member\":false}", granted.replace("true", "\"true\""),
                "{\"member\":false,\"grant_present\":true}")) {
            respond(200, unknown, null);
            assertThatThrownBy(() -> api.grantStatus("team", "test", "env", "alice")).isInstanceOf(SottoClient.Failure.class);
        }
        respond(404, "", "not_found");
        assertThatThrownBy(() -> api.grantStatus("team", "test", "env", "alice")).isInstanceOf(SottoClient.Failure.class);
    }

    @Test
    void timesOutWhenMetadataResponseHeadersArriveButTheBodyStalls() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        var finishBody = new CountDownLatch(1);
        var route = "/integrations/access/v1/orgs/team-1/connection-status";
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(route, exchange -> {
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
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + route);
            when(http.<byte[]>sendAsync(any(), any())).thenAnswer(call -> {
                HttpRequest signed = call.getArgument(0);
                var request = HttpRequest.newBuilder(uri).timeout(signed.timeout().orElseThrow()).GET().build();
                return loopback.sendAsync(request, call.getArgument(1));
            });
            var attempt = executor.submit(() -> client.signedGet("orgs/team-1/connection-status", Outcome.class));
            try {
                assertThat(bodyStarted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> attempt.get(12, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .cause().isInstanceOfSatisfying(SottoClient.Failure.class,
                                failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.TIMEOUT));
            } finally {
                finishBody.countDown();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void preservesFailureSemanticsAndOmitsUpstreamBodies() throws Exception {
        for (var entry : Map.of(401, SottoClient.Kind.UNAUTHENTICATED, 403, SottoClient.Kind.FORBIDDEN,
                409, SottoClient.Kind.CONFLICT, 429, SottoClient.Kind.RATE_LIMITED, 503, SottoClient.Kind.UNAVAILABLE,
                302, SottoClient.Kind.UNEXPECTED, 200, SottoClient.Kind.INVALID_RESPONSE).entrySet()) {
            respond(entry.getKey(), "private body", null);
            assertThatThrownBy(() -> client.signedPost("connection-attempts/redeem", Map.of("code", "example"), Outcome.class))
                    .isInstanceOfSatisfying(SottoClient.Failure.class, f -> {
                        assertThat(f.kind()).isEqualTo(entry.getValue());
                        assertThat(f.getMessage()).doesNotContain("private body", "example");
                    });
        }
        when(http.<byte[]>sendAsync(any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new HttpTimeoutException("timeout")));
        assertThatThrownBy(() -> client.scopedGet(credential, "members/alice", Outcome.class))
                .isInstanceOfSatisfying(SottoClient.Failure.class, f -> assertThat(f.kind()).isEqualTo(SottoClient.Kind.TIMEOUT));
        when(http.<byte[]>sendAsync(any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new IOException("private transport details")));
        assertThatThrownBy(() -> client.scopedGet(credential, "members/alice", Outcome.class))
                .isInstanceOfSatisfying(SottoClient.Failure.class, failure -> {
                    assertThat(failure.kind()).isEqualTo(SottoClient.Kind.UNAVAILABLE);
                    assertThat(failure).hasNoCause().hasMessageNotContaining("private transport details");
                });
    }
}
