package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import uk.co.getsotto.access.grantreviews.GrantReviewCampaigns;
import uk.co.getsotto.access.grantreviews.GrantReviewSchedules;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class GrantReviewCampaignIT {
    @Test
    void rehearsesOwnerAuthorisationReviewRemovalAndExport(@TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        try (var pg = postgres(); var api = FIXTURE.httpClient()) {
            pg.start();
            var owner = login(api, "campaign-owner");
            var recipient = login(api, "campaign-recipient");
            String org = createOrg(api, owner);
            URI members = SOTTO.resolve("/orgs/" + org + "/members");
            String recipientId = recipient.identity().userId();
            call(api, members, "POST", owner.cookie(), """
                    {"role":"admin","user_id":"%s"}
                    """.formatted(recipientId), 201);
            String environment = createEnvironment(api, owner, org);
            call(api, SOTTO.resolve("/environments/" + environment + "/grants"), "POST", owner.cookie(), """
                    {"user_id":"%s","enc_vault_key":"AQID"}
                    """.formatted(recipientId), 200);
            issuer.seedPaid(owner.identity().userId());
            issuer.seedPaid(recipientId);
            issuer.configure(org);
            issuer.awaitCloud(api);

            try (var app = start(pg, keyring(temp), "sotto_access", true); var web = browser(); var reviewerWeb = browser()) {
                String handoff = handoff(api, owner, org, "enable");
                String csrf = csrf(request(web, SETUP, null).body());
                var setup = postForm(web, SETUP, "code=" + encode(handoff) + "&_csrf=" + encode(csrf));
                assertThat(setup.statusCode()).isEqualTo(303);
                assertThat(request(web, SETUP.resolve(location(setup)), null).body()).contains("Sotto confirmed this setup.");

                URI schedule = SETUP.resolve("/orgs/" + org + "/grant-reviews");
                var settings = signInAt(web, owner, schedule);
                assertThat(postForm(web, schedule, "enabled=true&intervalDays=30&attempt=" + field(settings.body(), "attempt")
                        + "&_csrf=" + encode(csrf(settings.body()))).statusCode()).isEqualTo(303);
                var db = app.getBean(JdbcTemplate.class);
                db.update("UPDATE grant_review_schedules SET next_due_at = clock_timestamp() - interval '1 second'");
                var scheduler = app.getBean(GrantReviewSchedules.class);
                scheduler.createDueCampaigns();
                scheduler.createDueCampaigns();
                UUID campaign = db.queryForObject("SELECT id FROM grant_review_campaigns", UUID.class);
                assertThat(db.queryForObject("SELECT count(*) FROM grant_review_evidence", Integer.class)).isZero();
                URI page = URI.create(schedule + "/" + campaign);
                var waiting = request(web, page, null);
                assertThat(waiting.body()).contains("Waiting for owner authorisation");

                URI inventory = SOTTO.resolve("/integrations/access/v1/orgs/" + org + "/environments/" + environment
                        + "/grant-inventory");
                call(api, inventory, "PUT", owner.cookie(), null, 204);
                var issued = call(api, inventory, "POST", owner.cookie(), """
                        {"campaign_id":"%s"}
                        """.formatted(campaign), 200);
                String token = ProtocolFixture.JSON.readTree(issued.body()).required("token").asString();
                assertThat(postForm(web, URI.create(page + "/inventory"), "authorisations="
                        + encode(environment + " " + token) + "&_csrf=" + encode(csrf(waiting.body()))).statusCode())
                        .isEqualTo(303);
                var review = request(web, page, null);
                assertThat(review.body()).contains(recipientId, "Inventory evidence").doesNotContain(token);
                String grant = db.queryForObject("""
                        SELECT grant_id FROM grant_review_grants WHERE campaign_id = ? AND subject_id = ?
                        """, String.class, campaign, recipientId);
                String form = "grantId=" + encode(grant) + "&_csrf=" + encode(csrf(review.body()));
                assertThat(postForm(web, URI.create(page + "/assignments"), form + "&reviewer=" + encode(recipientId))
                        .statusCode()).isEqualTo(403);
                assertThat(postForm(web, URI.create(page + "/assignments"),
                        form + "&reviewer=" + encode(owner.identity().userId())).statusCode()).isEqualTo(303);
                assertThat(postForm(web, URI.create(page + "/decisions"), form + "&decision=REMOVE&reason=No+longer+needed")
                        .statusCode()).isEqualTo(303);
                assertThat(request(web, page, null).body()).doesNotContain("reviewer-" + grant, "decision-" + grant);
                String ownerGrant = db.queryForObject("""
                        SELECT grant_id FROM grant_review_grants WHERE campaign_id = ? AND subject_id = ?
                        """, String.class, campaign, owner.identity().userId());
                assertThat(postForm(web, URI.create(page + "/assignments"), "grantId=" + encode(ownerGrant)
                        + "&reviewer=" + encode(recipientId) + "&_csrf=" + encode(csrf(review.body()))).statusCode())
                        .isEqualTo(303);
                var assignedReview = signInAt(reviewerWeb, recipient, page);
                assertThat(postForm(reviewerWeb, URI.create(page + "/decisions"), "grantId=" + encode(ownerGrant)
                        + "&decision=KEEP&reason=Still+needed&_csrf=" + encode(csrf(assignedReview.body()))).statusCode())
                        .isEqualTo(303);
                assertThat(postForm(web, URI.create(page + "/complete"), "_csrf=" + encode(csrf(review.body())))
                        .statusCode()).isEqualTo(303);
                assertThat(db.queryForObject("SELECT state FROM grant_review_campaigns WHERE id = ?", String.class,
                        campaign)).isEqualTo("Completed");

                URI export = URI.create(page + "/export");
                var evidence = request(web, export, null);
                assertThat(evidence.statusCode()).isEqualTo(200);
                assertThat(evidence.headers().firstValue("Cache-Control")).contains("no-store");
                assertThat(evidence.body()).contains(recipientId, "REMOVE").doesNotContain(token, "AQID");
                assertThat(request(reviewerWeb, export, null).statusCode()).isIn(403, 404);

                var reviews = app.getBean(GrantReviewCampaigns.class);
                reviews.reconcilePendingRemovals();
                assertThat(db.queryForObject("SELECT count(*) FROM grant_review_pending_removals", Integer.class))
                        .isEqualTo(1);
                call(api, URI.create(members + "/" + recipientId), "DELETE", owner.cookie(), null, 200);
                db.update("UPDATE grant_review_pending_removals SET retry_at = clock_timestamp()");
                reviews.reconcilePendingRemovals();
                assertThat(db.queryForObject("SELECT count(*) FROM grant_review_pending_removals", Integer.class))
                        .isZero();
            }
        }
    }

    private static String field(String form, String name) {
        var input = java.util.regex.Pattern.compile("name=\"" + name + "\" value=\"([^\"]+)\"").matcher(form);
        assertThat(input.find()).as("field %s", name).isTrue();
        return encode(input.group(1));
    }
}
