package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class TemporaryAccessRenewalsIT {
    @Test
    void confirmsARenewalOnlyAfterSottoExtendsTheSameGrant(@TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        try (var pg = postgres(); var api = FIXTURE.httpClient()) {
            pg.start();
            var owner = login(api, "temporary-owner");
            var requester = login(api, "temporary-requester");
            String org = createOrg(api, owner);
            addMember(api, owner, SOTTO.resolve("/orgs/" + org + "/members"), requester);
            String environment = createEnvironment(api, owner, org);
            issuer.seedPaid(owner.identity().userId());
            issuer.seedPaid(requester.identity().userId());
            issuer.configure(org);
            issuer.awaitCloud(api);
            URI page = SETUP.resolve("/orgs/" + org + "/environments/" + environment);
            URI grant = SOTTO.resolve("/environments/" + environment + "/grants");
            String requesterId = requester.identity().userId();

            try (var app = start(pg, keyring(temp), "sotto_access", true, "access.reconciliation.interval=1s");
                 var ownerWeb = browser(); var requesterWeb = browser()) {
                String handoff = handoff(api, owner, org, "enable");
                String setup = csrf(request(ownerWeb, SETUP, null).body());
                var enabled = postForm(ownerWeb, SETUP, "code=" + encode(handoff) + "&_csrf=" + encode(setup));
                assertThat(enabled.statusCode()).isEqualTo(303);
                assertThat(request(ownerWeb, SETUP.resolve(location(enabled)), null).body())
                        .contains("Sotto confirmed this setup.");

                var db = app.getBean(JdbcTemplate.class);
                db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                        FIXTURE.issuer().toString(), org, environment, "Synthetic Development");

                call(api, grant, "POST", owner.cookie(),
                        ProtocolFixture.JSON.writeValueAsString(java.util.Map.of(
                                "user_id", requesterId, "enc_vault_key", "AQID")), 200);
                URI list = SOTTO.resolve("/environments/" + environment + "/grant-deadlines");
                var holders = ProtocolFixture.JSON.readTree(call(api, list, "GET", owner.cookie(), null, 200).body());
                long generation = 0;
                for (var holder : holders.required("items")) {
                    if (holder.required("user_id").asString().equals(requesterId)) {
                        generation = holder.required("grant_generation").asLong();
                    }
                }
                assertThat(generation).isPositive();
                URI deadline = URI.create(list + "/" + requesterId);
                Instant first = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(1200);
                call(api, deadline, "PUT", owner.cookie(), """
                        {"grant_generation":%d,"deadline_revision":null,"deadline_at":"%s"}
                        """.formatted(generation, first), 200);

                URI intake = URI.create(page + "/renewals");
                var form = signInAt(requesterWeb, requester, intake);
                URI editor = URI.create(page + "/review-policy");
                var edit = request(ownerWeb, editor, null);
                assertThat(edit.statusCode()).isEqualTo(200);
                var preview = editPolicy(ownerWeb, editor, edit.body(), "preview", "Link the Development ticket.");
                assertThat(preview.statusCode()).isEqualTo(200);
                assertThat(preview.body()).contains("Link the Development ticket.");
                assertThat(editPolicy(ownerWeb, editor, edit.body(), "save", "Link the Development ticket.").statusCode())
                        .isEqualTo(303);
                Instant agreed = first.plusSeconds(600);
                var stale = postForm(requesterWeb, intake, "policyVersion=0&grantGeneration=" + generation
                        + "&deadlineRevision=0&requestedEnd=" + encode(agreed.toString())
                        + "&_csrf=" + encode(csrf(form.body())));
                assertThat(stale.statusCode()).isEqualTo(409);
                form = request(requesterWeb, intake, null);
                assertThat(form.body()).contains("Link the Development ticket.");
                var submitted = postForm(requesterWeb, intake, "policyVersion=1&grantGeneration=" + generation + "&deadlineRevision=0&requestedEnd=" + encode(agreed.toString())
                        + "&_csrf=" + encode(csrf(form.body())));
                assertThat(submitted.statusCode()).isEqualTo(303);
                URI detail = SETUP.resolve(location(submitted));
                UUID id = UUID.fromString(detail.getPath().substring(detail.getPath().lastIndexOf('/') + 1));
                edit = request(ownerWeb, editor, null);
                assertThat(editPolicy(ownerWeb, editor, edit.body(), "save", "Include the incident reference.").statusCode())
                        .isEqualTo(303);
                var policyHistory = request(ownerWeb, editor, null);
                assertThat(policyHistory.body()).contains("Link the Development ticket.", "Include the incident reference.");
                var review = request(ownerWeb, detail, null);
                assertThat(review.body()).contains("Link the Development ticket.")
                        .doesNotContain("Include the incident reference.");
                var approved = postForm(ownerWeb, URI.create(detail + "/actions"),
                        "action=approve&approvedEnd=" + encode(agreed.toString())
                                + "&_csrf=" + encode(csrf(review.body())));
                assertThat(approved.statusCode()).isEqualTo(303);
                assertThat(state(db, id)).isEqualTo("Approved");

                call(api, deadline, "PUT", owner.cookie(), """
                        {"grant_generation":%d,"deadline_revision":0,"deadline_at":"%s"}
                        """.formatted(generation, agreed), 200);
                await().atMost(Duration.ofSeconds(75)).untilAsserted(() -> assertThat(state(db, id)).isEqualTo("Fulfilled"));
                assertThat(request(requesterWeb, detail, null).body()).contains("Fulfilled");
                var nextForm = request(requesterWeb, intake, null);
                assertThat(nextForm.body()).contains("Include the incident reference.");
                var next = postForm(requesterWeb, intake, "policyVersion=2&grantGeneration=" + generation + "&deadlineRevision=1&requestedEnd=" + encode(agreed.plusSeconds(600).toString())
                        + "&_csrf=" + encode(csrf(nextForm.body())));
                assertThat(next.statusCode()).isEqualTo(303);
                URI nextDetail = SETUP.resolve(location(next));
                var nextReview = request(ownerWeb, nextDetail, null);
                var declined = postForm(ownerWeb, URI.create(nextDetail + "/actions"),
                        "action=decline&_csrf=" + encode(csrf(nextReview.body())));
                assertThat(declined.statusCode()).isEqualTo(303);
                assertThat(request(requesterWeb, nextDetail, null).body())
                        .contains("Declined", "Include the incident reference.");
                assertThat(editPolicy(ownerWeb, editor, policyHistory.body(), "reset", "").statusCode()).isEqualTo(303);
                assertThat(request(requesterWeb, intake, null).body()).doesNotContain("Include the incident reference.");
                assertThat(request(requesterWeb, nextDetail, null).body()).contains("Include the incident reference.");
                var afterDecline = ProtocolFixture.JSON.readTree(call(api, list, "GET", owner.cookie(), null, 200).body());
                int matches = 0;
                for (var holder : afterDecline.required("items")) {
                    if (holder.required("user_id").asString().equals(requesterId)) {
                        matches++;
                        assertThat(holder.required("deadline_revision").asLong()).isEqualTo(1);
                        assertThat(Instant.parse(holder.required("deadline_at").asString())).isEqualTo(agreed);
                    }
                }
                assertThat(matches).isOne();
            }
        }
    }

    private static java.net.http.HttpResponse<String> editPolicy(java.net.http.HttpClient browser, URI editor,
            String form, String action, String instructions) throws Exception {
        return postForm(browser, editor, "action=" + action + "&instructions=" + encode(instructions)
                + "&attempt=" + field(form, "attempt") + "&publicationVersion=" + field(form, "publicationVersion")
                + "&version=" + field(form, "version") + "&_csrf=" + encode(csrf(form)));
    }

    private static String field(String form, String name) {
        var input = java.util.regex.Pattern.compile("name=\"" + name + "\" value=\"([^\"]+)\"").matcher(form);
        assertThat(input.find()).as("field %s", name).isTrue();
        return encode(input.group(1));
    }

    private static String state(JdbcTemplate db, UUID id) {
        return db.queryForObject("SELECT state FROM access_renewal_requests WHERE id = ?", String.class, id);
    }
}
