package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import uk.co.getsotto.access.requests.RequestRetention;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class WorkflowReadIT {
    private static final String WORKFLOW_ISSUER = "/integrations/access/workflow/v1";
    private static final String WORKFLOW_API = "/api/workflow/v1";
    private static final String LOOPBACK = "http://127.0.0.1:49152/access/callback";
    private static final String CLIENT = "client_id=sotto-access-cli";
    private static final Pattern NONCE = Pattern.compile("name=\"nonce\"\\s+value=\"([A-Za-z0-9_-]+)\"");
    private static final String REASON = "Read access for the handover";
    private static final String DECLINE_NOTE = "Use the reporting environment.";
    private static final String STAGING = "Payments staging";
    private static final String REPORTING = "Reporting";
    private static final String FOREIGN = "Foreign environment";

    @Test
    void delegatedReadsFollowBrowserVisibilityAndCurrentAuthority(@TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        try (var pg = postgres(); var api = FIXTURE.httpClient()) {
            pg.start();
            Owner owner = login(api, "workflow-read-owner");
            Owner admin = login(api, "workflow-read-admin");
            Owner requester = login(api, "workflow-read-requester");
            Owner ordinary = login(api, "workflow-read-ordinary");
            for (Owner person : List.of(owner, admin, requester, ordinary)) {
                issuer.seedPaid(person.identity().userId());
            }

            String org = createOrg(api, owner);
            String otherOrg = createOrg(api, owner);
            URI members = SOTTO.resolve("/orgs/" + org + "/members");
            addMember(api, owner, members, requester);
            addMember(api, owner, members, ordinary);
            addMember(api, owner, SOTTO.resolve("/orgs/" + otherOrg + "/members"), ordinary);
            call(api, members, "POST", owner.cookie(),
                    "{\"role\":\"admin\",\"user_id\":\"" + admin.identity().userId() + "\"}", 201);
            String staging = createEnvironment(api, owner, org);
            String reporting = createEnvironment(api, owner, org);
            String foreign = createEnvironment(api, owner, otherOrg);
            issuer.configure(org + "," + otherOrg);
            issuer.awaitCloud(api);
            for (String admitted : List.of(org, otherOrg)) {
                await().atMost(Duration.ofSeconds(45)).until(() -> {
                    var status = request(api, SOTTO.resolve(API + admitted + "/connection"), owner.cookie());
                    return status.statusCode() == 200
                            && ProtocolFixture.JSON.readTree(status.body()).path("pilot_admitted").asBoolean();
                });
            }

            try (var app = start(pg, keyring(temp), "sotto_access", true, "access.workflow-api.enabled=true",
                         "access.workflow-actions.enabled=true");
                    var setupWeb = browser(); var requesterWeb = browser();
                    var adminWeb = browser(); var ordinaryWeb = browser()) {
                for (String admitted : List.of(org, otherOrg)) {
                    PackagedAccessFixture.connect(setupWeb, handoff(api, owner, admitted, "enable"));
                }
                var db = app.getBean(JdbcTemplate.class);
                seedPublication(db, org, staging, STAGING);
                seedPublication(db, org, reporting, REPORTING);
                seedPublication(db, otherOrg, foreign, FOREIGN);

                URI catalogue = browserOrg(org, "/environments");
                URI stagingPage = URI.create(catalogue + "/" + staging);
                URI reportingPage = URI.create(catalogue + "/" + reporting);
                signInAt(requesterWeb, requester, stagingPage);
                signInAt(adminWeb, admin, browserOrg(org, "/reviews"));
                URI foreignPage = browserOrg(otherOrg, "/environments/" + foreign);
                signInAt(ordinaryWeb, ordinary, foreignPage);
                URI otherRequest = submitRequest(ordinaryWeb, foreignPage);

                URI declined = submitRequest(requesterWeb, stagingPage);
                var declineForms = Pattern.compile("<form[^>]*>.*?</form>", Pattern.DOTALL)
                        .matcher(browserPage(adminWeb, declined));
                String declineForm = declineForms.results().map(match -> match.group())
                        .filter(form -> form.contains("name=\"declineNote\"")).findFirst().orElseThrow();
                assertThat(postForm(adminWeb, URI.create(declined + "/actions"),
                        "action=decline&declineNote=" + encode(DECLINE_NOTE) + "&_csrf=" + encode(csrf(declineForm)))
                        .statusCode()).isEqualTo(303);
                URI pending = submitRequest(requesterWeb, stagingPage);
                URI approved = submitRequest(requesterWeb, reportingPage);
                assertThat(action(adminWeb, approved, csrf(browserPage(adminWeb, approved)), "approve").statusCode())
                        .isEqualTo(303);

                String requesterToken = authorise(api, requester);
                String adminToken = authorise(api, admin);
                String ordinaryToken = authorise(api, ordinary);
                String scope = "/orgs/" + org;
                String otherScope = "/orgs/" + otherOrg;
                assertMutationDenied(api, requesterToken, scope + "/environments/" + staging + "/requests", "{}");
                assertMutationDenied(api, adminToken, pending.getPath() + "/actions",
                        "{\"action\":\"approve\",\"expectedState\":\"Pending\"}");

                var environments = page(read(api, requesterToken, scope + "/environments", 200), false);
                assertThat(environments).hasSize(2);
                assertEnvironment(environments.get(0), staging, STAGING);
                assertEnvironment(environments.get(1), reporting, REPORTING);
                assertThat(browserPage(requesterWeb, catalogue)).contains(stagingPage.getPath(), reportingPage.getPath())
                        .doesNotContain(foreign, FOREIGN);
                var otherEnvironments = page(read(api, ordinaryToken, otherScope + "/environments", 200), false);
                assertThat(otherEnvironments).hasSize(1);
                assertEnvironment(otherEnvironments.get(0), foreign, FOREIGN);

                var open = page(read(api, requesterToken, scope + "/my-requests?state=open", 200), false);
                assertThat(open).hasSize(2);
                assertOwnRequest(open.get(0), approved, reporting, REPORTING, "Approved");
                assertOwnRequest(open.get(1), pending, staging, STAGING, "Pending");
                var completed = page(read(api, requesterToken, scope + "/my-requests?state=completed", 200), false);
                assertThat(completed).hasSize(1);
                assertOwnRequest(completed.get(0), declined, staging, STAGING, "Declined");
                assertThat(browserPage(requesterWeb, browserOrg(org, "/my-requests")))
                        .contains(approved.getPath(), pending.getPath()).doesNotContain(declined.getPath());
                assertThat(browserPage(requesterWeb, browserOrg(org, "/my-requests/completed")))
                        .contains(declined.getPath()).doesNotContain(approved.getPath(), pending.getPath());

                assertReview(api, adminToken, scope + "/reviews?state=pending", pending, STAGING,
                        requester, open.get(1), false);
                assertReview(api, adminToken, scope + "/reviews?state=awaiting-grant", approved, REPORTING,
                        requester, open.get(0), true);
                assertThat(browserPage(adminWeb, browserOrg(org, "/reviews")))
                        .contains(pending.getPath()).doesNotContain(approved.getPath(), otherRequest.getPath());
                assertThat(browserPage(adminWeb, browserOrg(org, "/reviews/awaiting-grant")))
                        .contains(approved.getPath()).doesNotContain(pending.getPath(), otherRequest.getPath());

                JsonNode history = read(api, requesterToken, declined.getPath(), 200);
                assertThat(history.propertyNames()).containsExactlyInAnyOrder(
                        "id", "organisation", "environment", "label", "requester", "reason", "state", "events");
                assertThat(history.required("id").asString()).isEqualTo(id(declined));
                assertThat(history.required("organisation").asString()).isEqualTo(org);
                assertThat(history.required("environment").asString()).isEqualTo(staging);
                assertThat(history.required("label").asString()).isEqualTo(STAGING);
                assertThat(history.required("requester").asString()).isEqualTo(requester.identity().userId());
                assertThat(history.required("reason").asString()).isEqualTo(REASON);
                assertThat(history.required("state").asString()).isEqualTo("Declined");
                var events = history.required("events");
                assertThat(events).hasSize(2);
                assertTransition(events.get(0), "Pending", requester, null);
                assertTransition(events.get(1), "Declined", admin, DECLINE_NOTE);
                assertThat(read(api, adminToken, declined.getPath(), 200)).isEqualTo(history);
                assertThat(browserPage(requesterWeb, declined)).contains(STAGING, REASON, DECLINE_NOTE);

                error(api, requesterToken, scope + "/reviews?state=pending", 403, "forbidden");
                error(api, ordinaryToken, scope + "/reviews?state=awaiting-grant", 403, "forbidden");
                error(api, ordinaryToken, declined.getPath(), 404, "not_found");
                assertThat(page(read(api, ordinaryToken, scope + "/my-requests?state=open", 200), false)).isEmpty();
                error(api, requesterToken, otherScope + "/environments", 403, "forbidden");
                error(api, adminToken, otherScope + "/reviews?state=pending", 403, "forbidden");
                error(api, requesterToken, otherRequest.getPath(), 404, "not_found");
                assertThat(request(ordinaryWeb, declined, null).statusCode()).isEqualTo(404);

                var cookieOnly = request(requesterWeb, SETUP.resolve(WORKFLOW_API + scope + "/my-requests"), null);
                assertThat(cookieOnly.statusCode()).isEqualTo(401);
                assertThat(cookieOnly.headers().firstValue("Location")).isEmpty();
                var unsupported = request(api, SETUP.resolve("/api/workflow/v0" + scope + "/my-requests"), null);
                assertThat(unsupported.statusCode()).isEqualTo(404);
                assertThat(ProtocolFixture.JSON.readTree(unsupported.body()).required("error").asString())
                        .isEqualTo("unsupported_version");

                issuer.setCoverageEnd(admin.identity().userId(), 1);
                var exportOnly = read(api, adminToken, scope + "/reviews", 200);
                assertThat(exportOnly.required("reviewAllowed").asBoolean()).isFalse();
                assertThat(read(api, adminToken, declined.getPath(), 200)).isEqualTo(history);
                issuer.setCoverageEnd(admin.identity().userId(), -1);

                call(api, URI.create(members + "/" + admin.identity().userId()), "POST", owner.cookie(),
                        "{\"role\":\"member\",\"expected_role\":\"admin\"}", 200);
                error(api, adminToken, scope + "/reviews?state=pending", 403, "forbidden");
                error(api, adminToken, declined.getPath(), 404, "not_found");
                assertThat(request(adminWeb, declined, null).statusCode()).isEqualTo(404);
                assertThat(page(read(api, adminToken, scope + "/environments", 200), false)).hasSize(2);

                assertCompletedContinuation(api, db, requesterToken, org, staging, requester, declined,
                        () -> ReflectionTestUtils.invokeMethod(app.getBean(RequestRetention.class), "expire"));

                call(api, SOTTO.resolve("/auth/logout"), "POST", requester.cookie(), null, 204);
                error(api, requesterToken, declined.getPath(), 401, "invalid_token");
                assertThat(read(api, ordinaryToken, otherRequest.getPath(), 200).required("id").asString())
                        .isEqualTo(id(otherRequest));

                issuer.configure("@offline");
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                        error(api, ordinaryToken, otherRequest.getPath(), 503, "unavailable"));
            }
        }
    }

    private static void assertCompletedContinuation(HttpClient api, JdbcTemplate db, String token,
            String org, String environment, Owner requester, URI existing, Runnable expire) throws Exception {
        String issuer = FIXTURE.issuer().toString();
        String user = requester.identity().userId();
        var expected = new ArrayList<String>();
        expected.add(id(existing));
        var seeded = new ArrayList<String>();
        Instant submitted = Instant.now().minus(1, ChronoUnit.DAYS);
        for (int i = 0; i < 15; i++) {
            UUID request = UUID.randomUUID();
            db.update("""
                    INSERT INTO access.access_requests (id, issuer, org_id, env_id, requester_id, label, state)
                    VALUES (?, ?, ?, ?, ?, ?, 'Declined')
                    """, request, issuer, org, environment, user, STAGING);
            // Give the disposable requests the same submission time to exercise the UUID tie-break.
            db.update("""
                    INSERT INTO access.request_history (request_id, state, actor_id, recorded_at)
                    VALUES (?, 'Pending', ?, ?), (?, 'Declined', ?, ?)
                    """, request, user, Timestamp.from(submitted), request, user, Timestamp.from(submitted.plusSeconds(1)));
            seeded.add(request.toString());
        }
        seeded.sort(Comparator.reverseOrder());
        expected.addAll(seeded);
        expire.run();

        String path = "/orgs/" + org + "/my-requests?state=completed";
        var firstPage = read(api, token, path, 200);
        var firstIds = requestIds(firstPage.required("items").values());
        assertThat(firstIds).containsExactlyElementsOf(expected.subList(0, 12));
        String cursor = firstPage.required("nextCursor").asString();
        assertThat(cursor).isNotBlank();

        assertThat(db.update("DELETE FROM access.access_requests WHERE id = ?", UUID.fromString(firstIds.getLast())))
                .isEqualTo(1);
        var remaining = page(read(api, token, path + "&cursor=" + cursor, 200), false);
        var seen = new ArrayList<>(firstIds);
        seen.addAll(requestIds(remaining));
        assertThat(seen).doesNotHaveDuplicates().containsExactlyElementsOf(expected);
    }

    private static List<String> requestIds(Collection<JsonNode> items) {
        return items.stream().map(item -> item.required("id").asString()).toList();
    }

    private static void seedPublication(JdbcTemplate db, String org, String environment, String label) {
        db.update("INSERT INTO access.environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                FIXTURE.issuer().toString(), org, environment, label);
    }

    private static URI browserOrg(String org, String suffix) {
        return SETUP.resolve("/orgs/" + org + suffix);
    }

    private static String browserPage(HttpClient web, URI page) throws Exception {
        var response = request(web, page, null);
        assertThat(response.statusCode()).as("browser GET %s", page.getPath()).isEqualTo(200);
        return response.body();
    }

    private static URI submitRequest(HttpClient web, URI environment) throws Exception {
        var result = submit(web, URI.create(environment + "/requests"), csrf(browserPage(web, environment)), REASON);
        assertThat(result.statusCode()).isEqualTo(303);
        return SETUP.resolve(location(result));
    }

    private static String authorise(HttpClient api, Owner actor) throws Exception {
        var random = new SecureRandom();
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String verifier = encoder.encodeToString(random.generateSeed(32));
        String state = encoder.encodeToString(random.generateSeed(32));
        String challenge = encoder.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        var consentPage = request(api, SOTTO.resolve(WORKFLOW_ISSUER + "/authorize?" + CLIENT
                + "&response_type=code&scope=workflow%3Aread&redirect_uri=" + encode(LOOPBACK)
                + "&state=" + state + "&code_challenge=" + challenge + "&code_challenge_method=S256"), actor.cookie());
        assertThat(consentPage.statusCode()).as("Sotto workflow authorisation").isEqualTo(200);
        var nonce = NONCE.matcher(consentPage.body());
        assertThat(nonce.find()).as("Sotto consent nonce").isTrue();

        var consent = form("/consent", "nonce=" + nonce.group(1) + "&decision=allow")
                .header("Cookie", actor.cookie()).header("Origin", SOTTO.resolve("").toString().replaceFirst("/$", ""));
        var redirect = api.send(consent.build(), HttpResponse.BodyHandlers.discarding());
        assertThat(redirect.statusCode()).isEqualTo(303);
        URI callback = location(redirect);
        assertThat(callback.toString().startsWith(LOOPBACK + "?")).isTrue();
        var callbackFields = query(callback);
        assertThat(callbackFields.get("state")).isEqualTo(state);
        String code = callbackFields.get("code");
        assertThat(code).hasSize(43);

        var exchange = form("/token", CLIENT + "&grant_type=authorization_code&redirect_uri=" + encode(LOOPBACK)
                + "&code=" + encode(code) + "&code_verifier=" + verifier);
        var token = api.send(exchange.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(token.statusCode()).as("Sotto workflow token exchange").isEqualTo(200);
        var result = ProtocolFixture.JSON.readTree(token.body());
        assertThat(result.required("token_type").asString()).isEqualTo("Bearer");
        assertThat(result.required("scope").asString()).isEqualTo("workflow:read");
        return result.required("access_token").asString();
    }

    private static HttpRequest.Builder form(String path, String fields) {
        return HttpRequest.newBuilder(SOTTO.resolve(WORKFLOW_ISSUER + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(fields));
    }

    private static void assertMutationDenied(HttpClient api, String token, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(SETUP.resolve(WORKFLOW_API + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = api.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(ProtocolFixture.JSON.readTree(response.body()).required("error").asString()).isEqualTo("invalid_token");
    }

    private static JsonNode read(HttpClient api, String token, String path, int status) throws Exception {
        var request = HttpRequest.newBuilder(SETUP.resolve(WORKFLOW_API + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build();
        var response = api.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("workflow GET %s", path).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        if (status == 401) {
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        }
        return ProtocolFixture.JSON.readTree(response.body());
    }

    private static void error(HttpClient api, String token, String path, int status, String code) throws Exception {
        var error = read(api, token, path, status);
        assertThat(error.propertyNames()).containsExactly("error");
        assertThat(error.required("error").asString()).isEqualTo(code);
    }

    private static List<JsonNode> page(JsonNode page, boolean review) {
        if (review) {
            assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor", "reviewAllowed");
            assertThat(page.required("reviewAllowed").asBoolean()).isTrue();
        } else {
            assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
        }
        assertThat(page.required("nextCursor").isNull()).isTrue();
        assertThat(page.required("items").isArray()).isTrue();
        return List.copyOf(page.required("items").values());
    }

    private static String id(URI detail) {
        return detail.getPath().substring("/requests/".length());
    }

    private static void assertEnvironment(JsonNode item, String environment, String label) {
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "label");
        assertThat(item.required("id").asString()).isEqualTo(environment);
        assertThat(item.required("label").asString()).isEqualTo(label);
    }

    private static void assertOwnRequest(JsonNode item, URI detail, String environment, String label, String state) {
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "label", "environment", "state", "submittedAt");
        assertThat(item.required("id").asString()).isEqualTo(id(detail));
        assertThat(item.required("environment").asString()).isEqualTo(environment);
        assertThat(item.required("label").asString()).isEqualTo(label);
        assertThat(item.required("state").asString()).isEqualTo(state);
        assertThat(Instant.parse(item.required("submittedAt").asString())).isBeforeOrEqualTo(Instant.now());
    }

    private static void assertReview(HttpClient api, String token, String path, URI detail, String label,
            Owner requester, JsonNode ownRequest, boolean approved) throws Exception {
        var items = page(read(api, token, path, 200), true);
        assertThat(items).hasSize(1);
        var item = items.getFirst();
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "label", "requester", "submittedAt", "approvedAt");
        assertThat(item.required("id").asString()).isEqualTo(id(detail));
        assertThat(item.required("label").asString()).isEqualTo(label);
        assertThat(item.required("requester").asString()).isEqualTo(requester.identity().userId());
        assertThat(item.required("submittedAt")).isEqualTo(ownRequest.required("submittedAt"));
        if (approved) {
            assertThat(Instant.parse(item.required("approvedAt").asString()))
                    .isAfterOrEqualTo(Instant.parse(item.required("submittedAt").asString()));
        } else {
            assertThat(item.required("approvedAt").isNull()).isTrue();
        }
    }

    private static void assertTransition(JsonNode event, String state, Owner actor, String declineNote) {
        assertThat(event.propertyNames()).containsExactlyInAnyOrder("state", "actor", "at", "closureReason", "declineNote");
        assertThat(event.required("state").asString()).isEqualTo(state);
        assertThat(event.required("actor").asString()).isEqualTo(actor.identity().userId());
        assertThat(Instant.parse(event.required("at").asString())).isBeforeOrEqualTo(Instant.now());
        assertThat(event.required("closureReason").isNull()).isTrue();
        if (declineNote == null) {
            assertThat(event.required("declineNote").isNull()).isTrue();
        } else {
            assertThat(event.required("declineNote").asString()).isEqualTo(declineNote);
        }
    }
}
