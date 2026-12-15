package uk.co.getsotto.access;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApplicationPostgresIT {

    private static final String USER = "sotto_access";
    private static final String PASSWORD = "test-access";
    private static final String ACCESS_DATABASE = "sotto_access";
    private static final String FAILED_MIGRATION_DATABASE = "sotto_access_failed_migration";
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8")
            .withUsername("postgres")
            .withDatabaseName("postgres")
            .withEnv("ACCESS_DB_PASSWORD", PASSWORD)
            .withCopyFileToContainer(MountableFile.forHostPath("scripts/provision-access.sql"),
                    "/docker-entrypoint-initdb.d/10-access.sql");

    @BeforeAll
    static void startPostgres() throws Exception {
        POSTGRES.start();
        var result = POSTGRES.execInContainer("psql", "-U", "postgres", "-d", "postgres",
                "-v", "ON_ERROR_STOP=1",
                "-c", "CREATE DATABASE sotto",
                "-c", "REVOKE CONNECT, TEMPORARY ON DATABASE sotto FROM PUBLIC",
                "-c", "CREATE DATABASE " + FAILED_MIGRATION_DATABASE + " TEMPLATE " + ACCESS_DATABASE,
                "-c", "REVOKE ALL ON DATABASE " + FAILED_MIGRATION_DATABASE + " FROM PUBLIC",
                "-c", "GRANT CONNECT ON DATABASE " + FAILED_MIGRATION_DATABASE + " TO " + USER);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @Test
    void migratesItsSchemaAndServesTheBrowserShell() throws Exception {
        try (var application = start(ACCESS_DATABASE);
                var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            int port = ((WebServerApplicationContext) application).getWebServer().getPort();
            URI origin = URI.create("http://127.0.0.1:" + port);

            var page = get(client, origin.resolve("/"));
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.headers().firstValue("Content-Type")).hasValueSatisfying(
                    value -> assertThat(value).startsWith("text/html"));
            assertThat(page.body()).contains("<h1>Sotto Access</h1>", "href=\"/css/access.css\"");

            var stylesheet = get(client, origin.resolve("/css/access.css"));
            assertThat(stylesheet.statusCode()).isEqualTo(200);
            assertThat(stylesheet.headers().firstValue("Content-Type")).hasValueSatisfying(
                    value -> assertThat(value).startsWith("text/css"));

            var health = get(client, origin.resolve("/actuator/health"));
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body()).contains("\"status\":\"UP\"");

            try (var connection = DriverManager.getConnection(databaseUrl(ACCESS_DATABASE), USER, PASSWORD);
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("""
                            SELECT installed_by FROM access.flyway_schema_history
                            WHERE version = '1' AND success
                            """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("installed_by")).isEqualTo(USER);
            }
        }
    }

    @Test
    void registeredApplicationServesTheRequestReasonScript(@TempDir Path keys) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var keyPair = generator.generateKeyPair();
        var privateKey = Files.writeString(keys.resolve("private.pem"),
                Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
        var publicKey = Files.writeString(keys.resolve("public.pem"),
                Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));

        try (var application = start(ACCESS_DATABASE,
                    "--access.sotto.enabled=true",
                    "--access.sotto.issuer=https://sotto.example.test/integrations/access/oidc",
                    "--access.sotto.callback=https://access.example.test/login/oauth2/code/sotto",
                    "--access.sotto.client-id=fixture-access",
                    "--access.sotto.private-key=" + privateKey,
                    "--access.sotto.public-key=" + publicKey);
                var client = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) application).getWebServer().getPort();
            URI origin = URI.create("http://127.0.0.1:" + port);

            var script = get(client, origin.resolve("/js/request-reason.js"));
            assertThat(script.statusCode()).isEqualTo(200);
            assertThat(script.headers().firstValue("Content-Type")).hasValueSatisfying(
                    value -> assertThat(value).contains("javascript"));
            assertThat(script.body()).contains("reason-count");
            var labelScript = get(client, origin.resolve("/js/environment-label.js"));
            assertThat(labelScript.statusCode()).isEqualTo(200);
            assertThat(labelScript.body()).contains("label-count");
            assertThat(get(client, origin.resolve("/js/unlisted.js")).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void accessRoleCannotConnectToTheSottoDatabase() {
        assertThatThrownBy(() -> {
            try (var connection = DriverManager.getConnection(databaseUrl("sotto"), USER, PASSWORD)) {
                assertThat(connection.isClosed()).isFalse();
            }
        }).isInstanceOfSatisfying(SQLException.class, failure -> {
            assertThat(failure.getSQLState()).isEqualTo("42501");
            assertThat(failure.getMessage()).contains("permission denied for database", "sotto");
        });
    }

    @Test
    void failedMigrationPreventsStartup(@TempDir Path migrations) throws Exception {
        // PostgreSQL runs concurrent index creation outside a transaction.
        Files.writeString(migrations.resolve("V999__broken.sql"),
                "CREATE INDEX CONCURRENTLY broken_index ON access.missing_migration_table (id);");
        assertThatThrownBy(() -> {
            // Session-level locks let Flyway retain the failed history row.
            try (var application = start(FAILED_MIGRATION_DATABASE,
                    "--spring.flyway.locations=classpath:db/migration,filesystem:" + migrations,
                    "--spring.flyway.postgresql.transactional-lock=false")) {
                assertThat(application.isActive()).isTrue();
            }
        }).hasStackTraceContaining("V999__broken.sql")
                .hasStackTraceContaining("missing_migration_table");

        try (var connection = DriverManager.getConnection(databaseUrl(FAILED_MIGRATION_DATABASE), USER, PASSWORD);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT success FROM access.flyway_schema_history WHERE version = '999'")) {
            assertThat(rows.next()).as("Flyway recorded the non-transactional failure").isTrue();
            assertThat(rows.getBoolean("success")).isFalse();
        }
    }

    private static ConfigurableApplicationContext start(String database, String... extra) {
        var args = new ArrayList<>(List.of(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--spring.datasource.url=" + databaseUrl(database),
                "--spring.datasource.username=" + USER,
                "--spring.datasource.password=" + PASSWORD));
        args.addAll(Arrays.asList(extra));
        return new SpringApplicationBuilder(SottoAccessApplication.class).run(args.toArray(String[]::new));
    }

    private static String databaseUrl(String name) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + name;
    }

    private static HttpResponse<String> get(HttpClient client, URI url) throws Exception {
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
