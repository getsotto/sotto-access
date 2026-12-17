package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class TemporaryAccessIT {
    @Test
    void followsTheApprovedDeadlineThroughAssistedRemoval(@TempDir Path temp) throws Exception {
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
                db.update("""
                        INSERT INTO environment_review_policies
                            (issuer, org_id, env_id, version, review_instructions, author_id)
                        VALUES (?, ?, ?, 1, 'Link the Development ticket.', ?)
                        """, FIXTURE.issuer().toString(), org, environment, owner.identity().userId());
                var intake = signInAt(requesterWeb, requester, page);
                assertThat(intake.body()).contains("requestedEnd", "Link the Development ticket.");
                Instant proposed = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(120);
                var submitted = postForm(requesterWeb, URI.create(page + "/requests"),
                        "policyVersion=1&requestedEnd=" + encode(proposed.toString()) + "&_csrf=" + encode(csrf(intake.body())));
                assertThat(submitted.statusCode()).isEqualTo(303);
                URI history = SETUP.resolve(location(submitted));
                UUID id = UUID.fromString(history.getPath().substring(history.getPath().lastIndexOf('/') + 1));
                db.update("""
                        INSERT INTO environment_review_policies (issuer, org_id, env_id, version, author_id)
                        VALUES (?, ?, ?, 2, ?)
                        """, FIXTURE.issuer().toString(), org, environment, owner.identity().userId());
                var review = signInAt(ownerWeb, owner, history);
                assertThat(review.body()).contains(proposed.toString(), "approvedEnd", "Link the Development ticket.");
                String reviewToken = csrf(review.body());
                URI actions = URI.create(history + "/actions");
                var expired = postForm(ownerWeb, actions,
                        "action=approve&approvedEnd=2000-01-01T00%3A00%3A00Z&_csrf=" + encode(reviewToken));
                assertThat(expired.statusCode()).isEqualTo(400);
                assertThat(workflowState(db, id)).isEqualTo("Pending");

                Instant agreed = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(60);
                var approved = postForm(ownerWeb, actions,
                        "action=approve&approvedEnd=" + encode(agreed.toString()) + "&_csrf=" + encode(reviewToken));
                assertThat(approved.statusCode()).isEqualTo(303);
                assertThat(request(requesterWeb, history, null).body()).contains(proposed.toString(), agreed.toString());

                share(api, owner, grant, requesterId);
                awaitStatus(db, id, "permanent");
                assertThat(workflowState(db, id)).isEqualTo("Approved");

                URI list = SOTTO.resolve("/environments/" + environment + "/grant-deadlines");
                var holders = ProtocolFixture.JSON.readTree(call(api, list, "GET", owner.cookie(), null, 200).body());
                long generation = 0;
                for (var holder : holders.required("items")) {
                    if (holder.required("user_id").asString().equals(requesterId)) {
                        generation = holder.required("grant_generation").asLong();
                    }
                }
                assertThat(generation).isPositive();
                URI deadlinePath = URI.create(list + "/" + requesterId);
                var incorrect = ProtocolFixture.JSON.readTree(call(api, deadlinePath, "PUT", owner.cookie(), """
                        {"grant_generation":%d,"deadline_revision":null,"deadline_at":"%s"}
                        """.formatted(generation, proposed), 200).body());
                awaitStatus(db, id, "mismatch");
                assertThat(workflowState(db, id)).isEqualTo("Approved");

                var deadline = ProtocolFixture.JSON.readTree(call(api, deadlinePath, "PUT", owner.cookie(), """
                        {"grant_generation":%d,"deadline_revision":%d,"deadline_at":"%s"}
                        """.formatted(generation, incorrect.required("deadline_revision").asLong(), agreed), 200).body());
                long revision = deadline.required("deadline_revision").asLong();
                awaitStatus(db, id, "scheduled");
                assertThat(workflowState(db, id)).isEqualTo("Fulfilled");
                awaitStatus(db, id, "overdue");
                assertThat(request(requesterWeb, history, null).body()).contains("Access may still be active");
                call(api, SOTTO.resolve("/environments/" + environment + "/grant"), "GET", requester.cookie(), null, 200);

                // Fence any in-flight reconciliation so the test cannot observe removal before re-grant.
                db.update("UPDATE access_requests SET next_check_at = clock_timestamp() + interval '10 minutes' WHERE id = ?", id);
                var snapshot = ProtocolFixture.JSON.readTree(call(api, SOTTO.resolve("/environments/" + environment + "/secrets"),
                        "GET", owner.cookie(), null, 200).body());
                call(api, SOTTO.resolve("/environments/" + environment + "/rotate"), "POST", owner.cookie(), """
                        {"base_revision":%d,"grants":[{"user_id":"%s","enc_vault_key":"AQID"}],"data_keys":[],
                         "deadline_revisions":[{"user_id":"%s","grant_generation":%d,"deadline_revision":%d}]}
                        """.formatted(snapshot.required("revision").asLong(), owner.identity().userId(),
                        requesterId, generation, revision), 200);
                call(api, SOTTO.resolve("/environments/" + environment + "/grant"), "GET", requester.cookie(), null, 404);
                share(api, owner, grant, requesterId);
                assertThat(db.queryForObject("SELECT observed_deadline_status FROM access_requests WHERE id = ?",
                        String.class, id)).isEqualTo("overdue");
                db.update("UPDATE access_requests SET next_check_at = clock_timestamp() WHERE id = ?", id);
                awaitStatus(db, id, "removed");
                assertThat(workflowState(db, id)).isEqualTo("Fulfilled");
                assertThat(request(requesterWeb, history, null).body()).contains("Sotto confirmed removal of the temporary grant");
                verifyArchivedDecision(pg, temp, org, id, generation, proposed, agreed);
                call(api, SOTTO.resolve("/environments/" + environment + "/grant"), "GET", requester.cookie(), null, 200);
            }
        }
    }

    private static void verifyArchivedDecision(PostgreSQLContainer pg, Path temp, String org, UUID id,
                                               long generation, Instant proposed, Instant agreed) throws Exception {
        databaseCommand(pg, "pg_dump", "-U", "sotto_access", "-d", "sotto_access", "-Fc",
                "-n", "access", "-f", "/tmp/access.dump");
        databaseCommand(pg, "createdb", "-U", "postgres", "-T", "template0", "recovered");
        databaseCommand(pg, "psql", "-X", "-U", "postgres", "-d", "recovered", "-v", "ON_ERROR_STOP=1",
                "-c", "REVOKE ALL ON DATABASE recovered FROM PUBLIC; GRANT CONNECT ON DATABASE recovered TO sotto_access; "
                        + "REVOKE ALL ON SCHEMA public FROM PUBLIC; CREATE SCHEMA access AUTHORIZATION sotto_access");
        CloudArchiveFixture.restore(pg, temp);

        var source = new DriverManagerDataSource(
                "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/recovered",
                "sotto_access", "fixture");
        var recovered = new JdbcTemplate(source);
        assertThat(recovered.queryForObject("""
                SELECT restore_check_at IS NOT NULL FROM access.organisation_connections WHERE org_id = ?
                """, Boolean.class, org)).isTrue();
        String status = recovered.queryForObject("""
                SELECT r.requested_end_at, h.approved_end_at, r.tracked_grant_generation, r.observed_deadline_status
                FROM access.access_requests r JOIN access.request_history h ON h.request_id = r.id
                WHERE r.id = ? AND h.state = 'Approved'
                """, (rs, row) -> {
            assertThat(rs.getObject(1, OffsetDateTime.class).toInstant()).isEqualTo(proposed);
            assertThat(rs.getObject(2, OffsetDateTime.class).toInstant()).isEqualTo(agreed);
            assertThat(rs.getLong(3)).isEqualTo(generation);
            return rs.getString(4);
        }, id);
        assertThat(status).isEqualTo("removed");
    }

    private static void databaseCommand(PostgreSQLContainer pg, String... command) throws Exception {
        var result = pg.execInContainer(command);
        assertThat(result.getExitCode()).as("%s: %s", command[0], result.getStderr()).isZero();
    }

    private static void share(HttpClient api, Owner owner, URI endpoint, String recipient) throws Exception {
        call(api, endpoint, "POST", owner.cookie(),
                "{\"user_id\":\"" + recipient + "\",\"enc_vault_key\":\"AQID\"}", 200);
    }

    private static String workflowState(JdbcTemplate db, UUID id) {
        return db.queryForObject("SELECT state FROM access_requests WHERE id = ?", String.class, id);
    }

    private static void awaitStatus(JdbcTemplate db, UUID id, String expected) {
        await().atMost(Duration.ofSeconds(75)).untilAsserted(() -> assertThat(db.queryForObject(
                "SELECT observed_deadline_status FROM access_requests WHERE id = ?", String.class, id)).isEqualTo(expected));
    }
}
