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
            var formerReviewer = login(api, "temporary-former-reviewer");
            var secondReviewer = login(api, "temporary-second-reviewer");
            String org = createOrg(api, owner);
            addMember(api, owner, SOTTO.resolve("/orgs/" + org + "/members"), requester);
            URI members = SOTTO.resolve("/orgs/" + org + "/members");
            addReviewer(api, owner, members, formerReviewer);
            addReviewer(api, owner, members, secondReviewer);
            String environment = createEnvironment(api, owner, org);
            String initialEnvironment = createEnvironment(api, owner, org);
            issuer.seedPaid(owner.identity().userId());
            issuer.seedPaid(requester.identity().userId());
            issuer.seedPaid(formerReviewer.identity().userId());
            issuer.seedPaid(secondReviewer.identity().userId());
            issuer.configure(org);
            issuer.awaitCloud(api);
            URI page = SETUP.resolve("/orgs/" + org + "/environments/" + environment);
            URI grant = SOTTO.resolve("/environments/" + environment + "/grants");
            String requesterId = requester.identity().userId();

            try (var app = start(pg, keyring(temp), "sotto_access", true, "access.reconciliation.interval=1s");
                 var ownerWeb = browser(); var requesterWeb = browser();
                 var formerWeb = browser(); var secondWeb = browser()) {
                String handoff = handoff(api, owner, org, "enable");
                String setup = csrf(request(ownerWeb, SETUP, null).body());
                var enabled = postForm(ownerWeb, SETUP, "code=" + encode(handoff) + "&_csrf=" + encode(setup));
                assertThat(enabled.statusCode()).isEqualTo(303);
                assertThat(request(ownerWeb, SETUP.resolve(location(enabled)), null).body())
                        .contains("Sotto confirmed this setup.");

                var db = app.getBean(JdbcTemplate.class);
                db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                        FIXTURE.issuer().toString(), org, environment, "Synthetic Development");

                var initialPage = SETUP.resolve("/orgs/" + org + "/environments/" + initialEnvironment);
                db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                        FIXTURE.issuer().toString(), org, initialEnvironment, "Synthetic initial request");
                String issuerId = FIXTURE.issuer().toString();
                URI groups = SETUP.resolve("/orgs/" + org + "/reviewer-groups");
                var newGroup = signInAt(ownerWeb, owner, groups);
                String remainingMembers = owner.identity().userId() + "\n" + secondReviewer.identity().userId();
                String allMembers = remainingMembers + "\n" + formerReviewer.identity().userId();
                assertThat(editGroup(ownerWeb, groups, newGroup.body(), null, "save", allMembers).statusCode())
                        .isEqualTo(303);
                UUID group = db.queryForObject("SELECT group_id FROM reviewer_groups WHERE issuer = ? AND org_id = ?",
                        UUID.class, issuerId, org);
                URI initialPolicy = URI.create(initialPage + "/review-policy");
                var initialEdit = request(ownerWeb, initialPolicy, null);
                assertThat(editPolicy(ownerWeb, initialPolicy, initialEdit.body(), "save", "", 2, group).statusCode())
                        .isEqualTo(303);
                var savedPolicy = request(ownerWeb, initialPolicy, null);
                assertThat(savedPolicy.body()).contains("Reviewer group <span>Off</span>");
                db.update("INSERT INTO notification_preferences (issuer, org_id, user_id) VALUES (?, ?, ?)",
                        issuerId, org, formerReviewer.identity().userId());
                var initialForm = signInAt(requesterWeb, requester, initialPage);
                var initial = postForm(requesterWeb, URI.create(initialPage + "/requests"),
                        "policyVersion=1&_csrf=" + encode(csrf(initialForm.body())));
                assertThat(initial.statusCode()).isEqualTo(303);
                URI initialDetail = SETUP.resolve(location(initial));
                UUID initialId = UUID.fromString(initialDetail.getPath().substring(initialDetail.getPath().lastIndexOf('/') + 1));
                var formerReview = signInAt(formerWeb, formerReviewer, initialDetail);
                assertThat(approve(formerWeb, initialDetail, formerReview.body(), null)).isEqualTo(303);
                assertThat(initialState(db, initialId)).isEqualTo("Pending");
                URI notifications = SETUP.resolve("/orgs/" + org + "/notifications");
                assertThat(request(formerWeb, notifications, null).body()).contains(initialId.toString());

                var groupForm = request(ownerWeb, URI.create(groups + "?groupId=" + group), null);
                assertThat(editGroup(ownerWeb, groups, groupForm.body(), group, "preview", remainingMembers).statusCode())
                        .isEqualTo(200);
                assertThat(editGroup(ownerWeb, groups, groupForm.body(), group, "save", remainingMembers).statusCode())
                        .isEqualTo(303);
                assertThat(editGroup(ownerWeb, groups, groupForm.body(), group, "save", allMembers).statusCode())
                        .isEqualTo(409);
                URI queue = SETUP.resolve("/orgs/" + org + "/reviews");
                assertThat(request(formerWeb, queue, null).body()).doesNotContain("Synthetic initial request");
                assertThat(request(formerWeb, notifications, null).body()).doesNotContain(initialId.toString());
                assertThat(approve(formerWeb, initialDetail, formerReview.body(), null)).isIn(403, 404);
                var ownerReview = request(ownerWeb, initialDetail, null);
                assertThat(approve(ownerWeb, initialDetail, ownerReview.body(), null)).isEqualTo(303);
                assertThat(initialState(db, initialId)).isEqualTo("Pending");
                var independentReview = signInAt(secondWeb, secondReviewer, initialDetail);
                assertThat(approve(secondWeb, initialDetail, independentReview.body(), null)).isEqualTo(303);
                assertThat(initialState(db, initialId)).isEqualTo("Approved");
                var grantHandoff = request(formerWeb, initialDetail, null);
                assertThat(grantHandoff.statusCode()).isEqualTo(200);
                assertThat(grantHandoff.body()).contains("Awaiting grant in Sotto");
                assertThat(db.queryForObject("SELECT count(*) FROM access_reviewer_votes WHERE request_id = ?",
                        Integer.class, initialId)).isEqualTo(3);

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
                var form = request(requesterWeb, intake, null);
                URI editor = URI.create(page + "/review-policy");
                var edit = request(ownerWeb, editor, null);
                var preview = editPolicy(ownerWeb, editor, edit.body(), "preview", "Link the Development ticket.", 2, group);
                assertThat(preview.statusCode()).isEqualTo(200);
                assertThat(preview.body()).contains("Link the Development ticket.");
                assertThat(editPolicy(ownerWeb, editor, edit.body(), "save", "Link the Development ticket.", 2, group).statusCode())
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
                assertThat(editPolicy(ownerWeb, editor, edit.body(), "save", "Include the incident reference.", 2, group).statusCode())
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
                assertThat(state(db, id)).isEqualTo("Pending");
                var secondReview = request(secondWeb, detail, null);
                assertThat(approve(secondWeb, detail, secondReview.body(), agreed)).isEqualTo(303);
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
                var nextSecondReview = request(secondWeb, nextDetail, null);
                assertThat(approve(secondWeb, nextDetail, nextSecondReview.body(), agreed.plusSeconds(600))).isEqualTo(303);
                var nextReview = request(ownerWeb, nextDetail, null);
                var declined = postForm(ownerWeb, URI.create(nextDetail + "/actions"),
                        "action=decline&_csrf=" + encode(csrf(nextReview.body())));
                assertThat(declined.statusCode()).isEqualTo(303);
                assertThat(request(requesterWeb, nextDetail, null).body())
                        .contains("Declined", "Include the incident reference.");
                assertThat(editPolicy(ownerWeb, editor, policyHistory.body(), "reset", "", 1).statusCode()).isEqualTo(303);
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
            String form, String action, String instructions, int threshold) throws Exception {
        return editPolicy(browser, editor, form, action, instructions, threshold, null);
    }

    private static java.net.http.HttpResponse<String> editPolicy(java.net.http.HttpClient browser, URI editor,
            String form, String action, String instructions, int threshold, UUID group) throws Exception {
        return postForm(browser, editor, "action=" + action + "&instructions=" + encode(instructions)
                + (group == null ? "" : "&reviewerGroupId=" + group)
                + "&reviewerThreshold=" + threshold
                + "&attempt=" + field(form, "attempt") + "&publicationVersion=" + field(form, "publicationVersion")
                + "&version=" + field(form, "version") + "&_csrf=" + encode(csrf(form)));
    }

    private static java.net.http.HttpResponse<String> editGroup(java.net.http.HttpClient browser, URI groups,
            String form, UUID group, String action, String members) throws Exception {
        return postForm(browser, groups, "action=" + action + "&label=Off&memberIds=" + encode(members)
                + (group == null ? "" : "&groupId=" + group + "&revision=" + field(form, "revision")) + "&attempt=" + field(form, "attempt")
                + "&_csrf=" + encode(csrf(form)));
    }

    private static String field(String form, String name) {
        var input = java.util.regex.Pattern.compile("name=\"" + name + "\" value=\"([^\"]+)\"").matcher(form);
        assertThat(input.find()).as("field %s", name).isTrue();
        return encode(input.group(1));
    }

    private static void addReviewer(java.net.http.HttpClient api, Owner owner, URI members, Owner reviewer) throws Exception {
        call(api, members, "POST", owner.cookie(), ProtocolFixture.JSON.writeValueAsString(java.util.Map.of(
                "user_id", reviewer.identity().userId(), "role", "admin")), 201);
    }

    private static int approve(java.net.http.HttpClient browser, URI detail, String form, Instant end) throws Exception {
        return postForm(browser, URI.create(detail + "/actions"), "action=approve"
                + (end == null ? "" : "&approvedEnd=" + encode(end.toString()))
                + "&_csrf=" + encode(csrf(form))).statusCode();
    }

    private static String initialState(JdbcTemplate db, UUID id) {
        return db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, id);
    }

    private static String state(JdbcTemplate db, UUID id) {
        return db.queryForObject("SELECT state FROM access_renewal_requests WHERE id = ?", String.class, id);
    }
}
