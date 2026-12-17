package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;
import static uk.co.getsotto.protocolgate.PackagedAccessFixture.*;

class PackagedReleaseIT {
    private static final int BASELINE_SCHEMA = 10;
    private static final int CANDIDATE_SCHEMA = 13;

    @ParameterizedTest
    @CsvSource({"sotto.release.image,true", "sotto.release.previous,false"})
    void servesRequestsAcrossFreshInstallAndUpgrade(String initialImage, boolean reminders, @TempDir Path temp) throws Exception {
        boolean upgrade = initialImage.equals("sotto.release.previous");
        int issuerPort = FIXTURE.issuer().getPort();
        Testcontainers.exposeHostPorts(issuerPort);
        try (var network = Network.newNetwork(); var pg = postgres().withNetwork(network).withNetworkAliases("postgres").withAccessToHost(true);
                var edge = edge(network); var api = FIXTURE.httpClient()) {
            pg.start();
            String hosts = hosts(pg);
            edge.start();
            Path keys = keyring(temp);
            Owner owner = login(api, "fixture-alice");
            Owner member = login(api, "fixture-bob");
            Owner reviewer = login(api, "fixture-reviewer");
            Owner outsider = login(api, "fixture-other-owner");
            String org = createOrg(api, owner);
            String otherOrg = createOrg(api, outsider);
            URI members = SOTTO.resolve("/orgs/" + org + "/members");
            addMember(api, owner, members, member);
            call(api, members, "POST", owner.cookie(), "{\"role\":\"admin\",\"user_id\":\"" + reviewer.identity().userId() + "\"}", 201);
            URI catalogue = SETUP.resolve("/orgs/" + org + "/environments");
            String first = createEnvironment(api, owner, org);
            String second = createEnvironment(api, owner, org);
            String third = createEnvironment(api, owner, org);
            URI approved, pending, declined, withdrawn;
            try (var app = image(initialImage, network, hosts, keys); var ownerWeb = browser(); var memberWeb = browser(); var reviewerWeb = browser()) {
                app.start();
                waitForAccess(api);
                assertSchema(pg, upgrade ? BASELINE_SCHEMA : CANDIDATE_SCHEMA);
                connect(ownerWeb, handoff(api, owner, org, "enable"));
                connect(ownerWeb, handoff(api, outsider, otherOrg, "enable"));
                String publisherToken = csrf(signInAt(ownerWeb, owner, catalogue).body());
                for (String env : List.of(first, second, third)) {
                    assertThat(publish(ownerWeb, catalogue, publisherToken, env, "Payments staging").statusCode()).isEqualTo(303);
                }
                URI page = URI.create(catalogue + "/" + first);
                String token = csrf(signInAt(memberWeb, member, page).body());
                declined = requestAccess(memberWeb, page, token);
                String reviewToken = csrf(signInAt(reviewerWeb, reviewer, declined).body());
                assertThat(action(reviewerWeb, declined, reviewToken, "decline").statusCode()).isEqualTo(303);
                approved = requestAccess(memberWeb, page, token);
                pending = requestAccess(memberWeb, URI.create(catalogue + "/" + second), token);
                assertThat(action(reviewerWeb, approved, reviewToken, "approve").statusCode()).isEqualTo(303);
                withdrawn = requestAccess(memberWeb, URI.create(catalogue + "/" + third), token);
            }
            if (upgrade) {
                sqlCommand(pg, "pg_dump", "-U", "sotto_access", "-d", "sotto_access",
                        "-Fc", "-n", "access", "-f", "/tmp/before-workflow-upgrade.dump");
            }
            try (var app = image("sotto.release.image", network, hosts, keys)
                         .withEnv("ACCESS_GRANT_REMINDERS_ENABLED", Boolean.toString(reminders))
                         .withEnv("ACCESS_GRANT_REMINDERS_INITIAL_WAIT", "0s");
                    var memberWeb = browser(); var otherWeb = browser(); var reviewerWeb = browser()) {
                app.start();
                waitForAccess(api);
                assertSchema(pg, CANDIDATE_SCHEMA);
                assertThat(signInAt(memberWeb, member, approved).body()).contains("Approved", "Payments staging", reviewer.identity().userId());
                assertThat(request(memberWeb, declined, null).body()).contains("<dd>Declined</dd>", reviewer.identity().userId());
                assertThat(request(memberWeb, pending, null).body()).contains("<dd>Pending</dd>");
                var openWithdrawal = request(memberWeb, withdrawn, null);
                assertThat(action(memberWeb, withdrawn, csrf(openWithdrawal.body()), "withdraw").statusCode()).isEqualTo(303);
                assertThat(request(memberWeb, withdrawn, null).body()).contains("<dd>Withdrawn</dd>");
                URI dashboard = SETUP.resolve("/orgs/" + org + "/dashboard");
                assertThat(request(memberWeb, dashboard, null).body())
                        .contains("Open My requests (1 pending, 1 awaiting grant)").doesNotContain("Review queue");
                assertThat(signInAt(reviewerWeb, reviewer, dashboard).body()).contains(
                        "Review queue (1 pending)", "Awaiting grant (1)", "Recent request activity");
                URI inbox = SETUP.resolve("/orgs/" + org + "/notifications");
                var preference = request(reviewerWeb, inbox, null);
                assertThat(postForm(reviewerWeb, inbox, "enabled=true&_csrf=" + encode(csrf(preference.body())))
                        .statusCode()).isEqualTo(303);
                if (reminders) {
                    await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> assertThat(request(reviewerWeb, inbox, null).body())
                            .contains("One overdue approval is awaiting a grant."));
                } else {
                    assertThat(request(reviewerWeb, inbox, null).body()).contains("In-app notifications are on")
                            .doesNotContain("Grants awaiting follow-up");
                }
                signInAt(otherWeb, outsider, SETUP.resolve("/orgs/" + otherOrg + "/environments"));
                var privateRequest = request(otherWeb, approved, null);
                assertThat(privateRequest.statusCode()).isEqualTo(404);
                assertThat(privateRequest.body()).doesNotContain("Payments staging");
                for (String env : List.of(first, second)) {
                    call(api, SOTTO.resolve("/environments/" + env + "/grants"), "POST", owner.cookie(),
                            "{\"user_id\":\"" + member.identity().userId() + "\",\"enc_vault_key\":\"AQID\"}", 200);
                }
                await().atMost(Duration.ofSeconds(45)).untilAsserted(() -> {
                    assertThat(request(memberWeb, approved, null).body()).contains("<dd>Fulfilled</dd>", "<strong>Approved</strong>");
                    assertThat(request(memberWeb, pending, null).body()).contains("<dd>Access already granted</dd>")
                            .doesNotContain("<strong>Approved</strong>");
                });
            }
            if (upgrade) {
                restorePriorArchive(pg);
                try (var prior = image("sotto.release.previous", network, hosts, keys)
                             .withEnv("SPRING_DATASOURCE_URL", "jdbc:postgresql://postgres:5432/recovered");
                        var memberWeb = browser()) {
                    prior.start();
                    waitForAccess(api);
                    await().atMost(Duration.ofSeconds(45)).untilAsserted(() ->
                            assertThat(sqlCommand(pg, "psql", "-XAt", "-U", "sotto_access", "-d", "recovered",
                                    "-c", "SELECT count(*) FROM access.available_organisation_connections").trim()).isEqualTo("2"));
                    assertThat(signInAt(memberWeb, member, approved).body()).contains("<strong>Approved</strong>");
                    assertThat(request(memberWeb, declined, null).body()).contains("<dd>Declined</dd>");
                    assertThat(request(memberWeb, withdrawn, null).body()).contains("<dd>Pending</dd>");
                    assertThat(request(memberWeb, catalogue, null).body()).contains("Payments staging");
                }
            }
        }
    }

    private static void restorePriorArchive(PostgreSQLContainer pg) throws Exception {
        sqlCommand(pg, "createdb", "-U", "postgres", "-T", "template0", "recovered");
        sqlCommand(pg, "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "recovered", "-c", """
                REVOKE ALL ON DATABASE recovered FROM PUBLIC;
                GRANT CONNECT ON DATABASE recovered TO sotto_access;
                REVOKE ALL ON SCHEMA public FROM PUBLIC;
                CREATE SCHEMA access AUTHORIZATION sotto_access
                """);
        pg.copyFileToContainer(MountableFile.forHostPath("scripts/restore-access-backup", 0755), "/tmp/restore-access-backup");
        sqlCommand(pg, "env", "PGUSER=sotto_access", "PGDATABASE=recovered",
                "/tmp/restore-access-backup", "/tmp/before-workflow-upgrade.dump");
        assertThat(sqlCommand(pg, "psql", "-XAt", "-U", "sotto_access", "-d", "recovered", "-c",
                "SELECT count(*) FROM access.organisation_connections WHERE restore_check_at IS NOT NULL").trim())
                .isEqualTo("2");
    }

    private static String sqlCommand(PostgreSQLContainer pg, String... command) throws Exception {
        var result = pg.execInContainer(command);
        assertThat(result.getExitCode()).as("%s: %s", command[0], result.getStderr()).isZero();
        return result.getStdout();
    }

    private static void assertSchema(PostgreSQLContainer pg, int version) throws Exception {
        var result = pg.execInContainer("psql", "-XAt", "-U", "sotto_access", "-d", "sotto_access", "-c",
                "SELECT max(version::int) FROM access.flyway_schema_history WHERE success AND version IS NOT NULL");
        assertThat(result.getExitCode()).isZero();
        assertThat(result.getStdout().trim()).isEqualTo(Integer.toString(version));
    }

}
