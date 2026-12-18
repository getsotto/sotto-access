package uk.co.getsotto.access.environments;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class EnvironmentCataloguePostgresIT {
    private static final String POSTGRES_IMAGE = "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8";

    @Test
    void cloudPublishesAndRelabelsOnlyWithCurrentExplicitPermissions() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var actor = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, actor);
            var connections = fixture.connections();
            var catalogue = fixture.catalogue();
            var scope = authorised(fixture.db(), connections, actor, "team");
            when(scope.ownsEnvironment("env")).thenReturn(true);
            when(connections.cloudPolicyEnabled()).thenReturn(true);
            var attempt = connections.requireMember("team", actor).activeAttempt();
            var allowed = new ConnectionApi.Eligibility(true, true, true, true, true, true, true);
            when(connections.eligibility("team", actor, attempt))
                    .thenReturn(new ConnectionApi.Eligibility(true, true, true, true));
            assertThat(catalogue.list(actor, "team", 1, "").canPublish()).isFalse();
            assertThatThrownBy(() -> catalogue.publish(actor, "team", "env", "Development"))
                    .isInstanceOf(AccessDeniedException.class);

            when(connections.eligibility("team", actor, attempt)).thenReturn(allowed);
            assertThatThrownBy(() -> catalogue.publish(actor, "team", "foreign", "Development"))
                    .isInstanceOf(EnvironmentCatalogue.Missing.class);
            catalogue.publish(actor, "team", "env", "Development");
            catalogue.publish(actor, "team", "env", "Development");
            var page = catalogue.list(actor, "team", 1, "");
            assertThat(page.entries()).containsExactly(new EnvironmentCatalogue.Environment("env", "Development"));
            assertThat(page.canPublish()).isTrue();
            assertThat(page.canRelabel()).isTrue();
            assertThat(page.canUnpublish()).isTrue();
            var original = catalogue.labelForEdit(actor, "team", "env");

            when(connections.eligibility("team", actor, attempt))
                    .thenReturn(new ConnectionApi.Eligibility(true, true, true, true, true, false, false));
            assertThatThrownBy(() -> catalogue.editLabel(actor, "team", "env", original.version(), "Denied"))
                    .isInstanceOf(AccessDeniedException.class);
            when(connections.eligibility("team", actor, attempt))
                    .thenThrow(new OrganisationConnections.MetadataUnavailable());
            assertThat(catalogue.list(actor, "team", 1, "").entries()).hasSize(1);
            assertThat(catalogue.list(actor, "team", 1, "").canRelabel()).isFalse();
            assertThatThrownBy(() -> catalogue.editLabel(actor, "team", "env", original.version(), "Unavailable"))
                    .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);

            doReturn(allowed).when(connections).eligibility("team", actor, attempt);
            when(scope.role()).thenReturn(ConnectionApi.Role.MEMBER);
            assertThatThrownBy(() -> catalogue.editLabel(actor, "team", "env", original.version(), "Demoted"))
                    .isInstanceOf(AccessDeniedException.class);
            when(scope.role()).thenReturn(ConnectionApi.Role.ADMIN);
            catalogue.editLabel(actor, "team", "env", original.version(), "Development QA");
            assertThat(catalogue.labelForEdit(actor, "team", "env").label()).isEqualTo("Development QA");
            var renamed = catalogue.labelForEdit(actor, "team", "env");
            doAnswer(call -> {
                fixture.db().update("""
                        UPDATE organisation_connections SET active_attempt = ? WHERE issuer = ? AND org_id = 'team'
                        """, UUID.randomUUID(), actor.issuer());
                return allowed;
            }).when(connections).eligibility("team", actor, attempt);
            assertThatThrownBy(() -> catalogue.editLabel(actor, "team", "env", renamed.version(), "Rotated"))
                    .isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
            assertThat(fixture.db().queryForObject("SELECT label FROM environment_publications", String.class))
                    .isEqualTo("Development QA");
        }
    }

    @Test
    void scopesLabelsAndKeepsConcurrentPublicationIdempotent() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var alice = new SottoIdentity("https://sotto.test:8443/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, alice);
            var db = fixture.db();
            var connections = fixture.connections();
            var catalogue = fixture.catalogue();
            var member = authorised(db, connections, alice, "team");
            when(member.ownsEnvironment("env")).thenReturn(true);
            try (var pool = Executors.newFixedThreadPool(2)) {
                Callable<String> publishId = () -> catalogue.publish(alice, "team", "env", "Payments staging");
                Callable<String> publishLink = () -> catalogue.publish(alice, "team",
                        "https://sotto.test:8443/app/orgs/team/environments/env", "Payments staging");
                for (var result : pool.invokeAll(List.of(publishId, publishLink))) {
                    assertThat(result.get()).isEqualTo("env");
                }
            }
            assertThat(db.queryForObject("SELECT count(*) FROM environment_publications", Integer.class)).isOne();
            assertThatThrownBy(() -> catalogue.publish(alice, "team", "env", "Different label"))
                    .isInstanceOfSatisfying(EnvironmentCatalogue.AlreadyPublished.class,
                            conflict -> assertThat(conflict.currentLabel).isEqualTo("Payments staging"));
            assertThat(catalogue.publish(alice, "team", "env", "Payments staging")).isEqualTo("env");
            assertThatThrownBy(() -> catalogue.publish(alice, "team", "missing", "Other"))
                    .isInstanceOf(EnvironmentCatalogue.Missing.class);
            for (String invalid : List.of(" ", "\u00a0", "multi\nline", "x".repeat(121))) {
                assertThatThrownBy(() -> catalogue.publish(alice, "team", "env", invalid))
                        .isInstanceOf(EnvironmentCatalogue.InvalidInput.class);
            }
            for (var tenant : List.of(new SottoIdentity(alice.issuer(), "bob"), new SottoIdentity("other-issuer", "alice"))) {
                String org = tenant.issuer().equals(alice.issuer()) ? "other-team" : "team";
                var other = authorised(db, connections, tenant, org);
                when(other.ownsEnvironment("env")).thenReturn(true);
                assertThat(catalogue.list(tenant, org, 1, "").entries()).isEmpty();
                catalogue.publish(tenant, org, "env", "Their own label");
            }

            when(member.role()).thenReturn(ConnectionApi.Role.MEMBER);
            assertThat(catalogue.list(alice, "team", 1, "").entries()).containsExactly(new EnvironmentCatalogue.Environment("env", "Payments staging"));
            assertThat(catalogue.list(alice, "team", 1, "").canPublish()).isFalse();
            assertThatThrownBy(() -> catalogue.publish(alice, "team", "env", "New")).isInstanceOf(AccessDeniedException.class);
            when(member.ownsEnvironment("env")).thenReturn(false);
            assertThat(catalogue.list(alice, "team", 1, "").entries()).isEmpty();
            when(member.ownsEnvironment("env")).thenThrow(mock(SottoClient.Failure.class));
            assertThatThrownBy(() -> catalogue.list(alice, "team", 1, "")).isInstanceOf(SottoClient.Failure.class);

            doAnswer(call -> {
                // The worker commits after the label was read, while an ownership response is in flight.
                db.update("""
                        UPDATE organisation_connections SET purge_confirmed = true, active_attempt = NULL, connection_id = NULL,
                            credential = NULL, key_id = NULL WHERE issuer = ? AND org_id = 'team'
                        """, alice.issuer());
                return true;
            }).when(member).ownsEnvironment("env");
            assertThatThrownBy(() -> catalogue.list(alice, "team", 1, "")).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        }
    }

    @Test
    void labelEditsRequireTheCurrentPublicationAndCurrentPermissions() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var alice = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, alice);
            var catalogue = fixture.catalogue();
            var scope = authorised(fixture.db(), fixture.connections(), alice, "team");
            when(scope.ownsEnvironment("env")).thenReturn(true);
            catalogue.publish(alice, "team", "env", "Billing stagin");
            var original = catalogue.labelForEdit(alice, "team", "env");

            catalogue.editLabel(alice, "team", "env", original.version(), " Billing staging ");
            var edited = catalogue.labelForEdit(alice, "team", "env");
            assertThat(edited.version()).isGreaterThan(original.version());
            assertThat(catalogue.list(alice, "team", 1, "").entries())
                    .containsExactly(new EnvironmentCatalogue.Environment("env", "Billing staging"));
            assertThatThrownBy(() -> catalogue.editLabel(alice, "team", "env", original.version(), "Stale edit"))
                    .isInstanceOfSatisfying(EnvironmentCatalogue.StaleEdit.class, stale -> assertThat(stale.current).isEqualTo(edited));
            assertThatThrownBy(() -> catalogue.publish(alice, "team", "env", "Different label"))
                    .isInstanceOfSatisfying(EnvironmentCatalogue.AlreadyPublished.class,
                            conflict -> assertThat(conflict.currentLabel).isEqualTo("Billing staging"));

            when(scope.role()).thenReturn(ConnectionApi.Role.MEMBER);
            assertThatThrownBy(() -> catalogue.editLabel(alice, "team", "env", edited.version(), "Role lost"))
                    .isInstanceOf(AccessDeniedException.class);
            when(scope.role()).thenReturn(ConnectionApi.Role.OWNER);
            when(scope.ownsEnvironment("env")).thenReturn(false);
            assertThatThrownBy(() -> catalogue.editLabel(alice, "team", "env", edited.version(), "Ownership lost"))
                    .isInstanceOf(EnvironmentCatalogue.Missing.class);
            when(scope.ownsEnvironment("env")).thenReturn(true);
            assertThat(catalogue.labelForEdit(alice, "team", "env")).isEqualTo(edited);

            fixture.db().update("UPDATE environment_publications SET published = false WHERE issuer = ? AND org_id = 'team' AND env_id = 'env'",
                    alice.issuer());
            assertThatThrownBy(() -> catalogue.editLabel(alice, "team", "env", edited.version(), "While unpublished"))
                    .isInstanceOf(EnvironmentCatalogue.Missing.class);
            catalogue.publish(alice, "team", "env", "Republished");
            assertThatThrownBy(() -> catalogue.editLabel(alice, "team", "env", edited.version(), "Before republishing"))
                    .isInstanceOf(EnvironmentCatalogue.StaleEdit.class);
            assertThat(catalogue.labelForEdit(alice, "team", "env").label()).isEqualTo("Republished");
        }
    }

    @Test
    void ordersLabelsAcrossPagesAndUsesTheIdToBreakTies() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var alice = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, alice);
            var catalogue = fixture.catalogue();
            var member = authorised(fixture.db(), fixture.connections(), alice, "team");
            when(member.ownsEnvironment(anyString())).thenReturn(true);
            var expected = List.of(
                    new EnvironmentCatalogue.Environment("env-13", "Accounts"),
                    new EnvironmentCatalogue.Environment("env-14", "billing"),
                    new EnvironmentCatalogue.Environment("env-04", "Payments 04"),
                    new EnvironmentCatalogue.Environment("env-05", "Payments 05"),
                    new EnvironmentCatalogue.Environment("env-06", "Payments 06"),
                    new EnvironmentCatalogue.Environment("env-07", "Payments 07"),
                    new EnvironmentCatalogue.Environment("env-08", "Payments 08"),
                    new EnvironmentCatalogue.Environment("env-09", "Payments 09"),
                    new EnvironmentCatalogue.Environment("env-10", "Payments 10"),
                    new EnvironmentCatalogue.Environment("env-11", "Payments 11"),
                    new EnvironmentCatalogue.Environment("env-12", "Payments 12"),
                    new EnvironmentCatalogue.Environment("env-02", "Shipping"),
                    new EnvironmentCatalogue.Environment("env-03", "Shipping"),
                    new EnvironmentCatalogue.Environment("env-01", "Zulu"));
            for (var entry : expected.reversed()) {
                catalogue.publish(alice, "team", entry.id(), entry.label());
            }
            when(member.role()).thenReturn(ConnectionApi.Role.MEMBER);

            var first = catalogue.list(alice, "team", 1, "");
            var second = catalogue.list(alice, "team", 2, "");
            assertThat(first.entries()).containsExactlyElementsOf(expected.subList(0, 12));
            assertThat(first.hasNext()).isTrue();
            assertThat(second.entries()).containsExactlyElementsOf(expected.subList(12, expected.size()));
            assertThat(second.hasNext()).isFalse();

            when(member.ownsEnvironment("env-02")).thenReturn(false);
            clearInvocations(member);
            var firstWorkflowPage = catalogue.workflowPage(alice, "team", null, null);
            assertThat(firstWorkflowPage.entries()).containsExactlyElementsOf(expected.subList(0, 11));
            assertThat(firstWorkflowPage.nextLabel()).isEqualTo("shipping");
            assertThat(firstWorkflowPage.nextId()).isEqualTo("env-02");
            verify(member, times(12)).ownsEnvironment(anyString());
            verify(member, never()).ownsEnvironment("env-03");

            var lastWorkflowPage = catalogue.workflowPage(alice, "team",
                    firstWorkflowPage.nextLabel(), firstWorkflowPage.nextId());
            assertThat(lastWorkflowPage.entries()).containsExactlyElementsOf(expected.subList(12, expected.size()));
            assertThat(lastWorkflowPage.nextLabel()).isNull();
            assertThat(lastWorkflowPage.nextId()).isNull();
        }
    }

    @Test
    void searchesPublishedLabelsBeforePagingAndKeepsOwnershipChecksWithinThePage() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var member = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, member);
            var catalogue = fixture.catalogue();
            var scope = authorised(fixture.db(), fixture.connections(), member, "team");
            when(scope.ownsEnvironment(anyString())).thenReturn(true);
            for (int i = 1; i <= 12; i++) {
                catalogue.publish(member, "team", "accounts-" + i, "Accounts team " + i);
                catalogue.publish(member, "team", "payments-" + i, "Payments staging %02d".formatted(i));
            }
            catalogue.publish(member, "team", "reporting", "Reporting staging");
            catalogue.publish(member, "team", "warehouse", "Warehouse staging %_");
            catalogue.publish(member, "team", "removed", "Archived staging");
            fixture.db().update("UPDATE environment_publications SET published = false WHERE issuer = ? AND org_id = 'team' AND env_id = 'removed'",
                    member.issuer());
            var otherTeam = authorised(fixture.db(), fixture.connections(), member, "other-team");
            when(otherTeam.ownsEnvironment("other")).thenReturn(true);
            catalogue.publish(member, "other-team", "other", "Other team's staging");
            when(scope.role()).thenReturn(ConnectionApi.Role.MEMBER);
            when(scope.ownsEnvironment("payments-2")).thenReturn(false);
            clearInvocations(scope);

            assertThat(catalogue.list(member, "team", 1, "").entries()).hasSize(12)
                    .allSatisfy(environment -> assertThat(environment.label()).startsWith("Accounts team "));
            clearInvocations(scope);
            var first = catalogue.list(member, "team", 1, "STAGING");
            assertThat(first.entries()).extracting(EnvironmentCatalogue.Environment::id)
                    .containsExactly("payments-1", "payments-3", "payments-4", "payments-5", "payments-6",
                            "payments-7", "payments-8", "payments-9", "payments-10", "payments-11", "payments-12");
            assertThat(first.hasNext()).isTrue();
            assertThat(first.canPublish()).isFalse();
            verify(scope, times(12)).ownsEnvironment(anyString());
            verify(scope, never()).ownsEnvironment("reporting");

            var second = catalogue.list(member, "team", 2, "STAGING");
            assertThat(second.entries()).extracting(EnvironmentCatalogue.Environment::id)
                    .containsExactly("reporting", "warehouse");
            assertThat(second.hasNext()).isFalse();
            assertThat(catalogue.list(member, "team", 1, "%_").entries())
                    .containsExactly(new EnvironmentCatalogue.Environment("warehouse", "Warehouse staging %_"));
        }
    }

    @Test
    void reviewerGroupsRequireOwnersAndKeepPolicyHistoryWhenMembershipIsEmptied() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var owner = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, owner);
            var connections = fixture.connections();
            var scope = authorised(fixture.db(), connections, owner, "team");
            when(scope.ownsEnvironment("env")).thenReturn(true);
            var groups = fixture.groups();
            assertThatThrownBy(() -> groups.page(owner, "team", null)).isInstanceOf(AccessDeniedException.class);

            when(scope.role()).thenReturn(ConnectionApi.Role.OWNER);
            UUID attempt = groups.page(owner, "team", null).attempt();
            var draft = new ReviewerGroups.Draft("Payments reviewers", "alice");
            String tooManyIds = java.util.stream.IntStream.range(0, 51)
                    .mapToObj(index -> "user-" + index).collect(java.util.stream.Collectors.joining(" "));
            assertThatThrownBy(() -> groups.change(owner, "team", attempt, null, null, ReviewerGroups.Action.SAVE,
                    new ReviewerGroups.Draft(draft.label(), tooManyIds)))
                    .isInstanceOfSatisfying(ReviewerGroups.Invalid.class, error -> assertThat(error.status).isEqualTo(400));
            groups.change(owner, "team", attempt, null, null, ReviewerGroups.Action.SAVE, draft);
            UUID group = groups.page(owner, "team", null).groups().getFirst().id();

            var catalogue = fixture.catalogue();
            catalogue.publish(owner, "team", "env", "Payments");
            var initial = new EnvironmentCatalogue.PolicyToken(attempt, 1, 0);
            assertThat(catalogue.reviewPolicy(owner, "team", "env", initial, EnvironmentCatalogue.PolicyAction.SAVE,
                    "", "1", group).status()).isEqualTo(503);
            when(connections.cloudPolicyEnabled()).thenReturn(true);
            when(connections.eligibility("team", owner, attempt))
                    .thenReturn(new ConnectionApi.Eligibility(true, true, true, true, true, true, true));
            when(connections.reviewerThreshold("team", attempt, "env", owner.userId(), 1, java.util.List.of()))
                    .thenReturn(ConnectionApi.ReviewerThreshold.INSUFFICIENT);
            assertThat(catalogue.reviewPolicy(owner, "team", "env", initial, EnvironmentCatalogue.PolicyAction.SAVE,
                    "", "1", group).status()).isEqualTo(303);

            long revision = groups.page(owner, "team", group).selected().revision();
            var empty = new ReviewerGroups.Draft(draft.label(), "");
            assertThat(groups.change(owner, "team", attempt, group, revision, ReviewerGroups.Action.PREVIEW, empty))
                    .isEqualTo(new ReviewerGroups.Preview(0, 1));
            groups.change(owner, "team", attempt, group, revision, ReviewerGroups.Action.SAVE, empty);
            assertThat(groups.page(owner, "team", group).selected().members()).isEmpty();

            var reset = new EnvironmentCatalogue.PolicyToken(attempt, 1, 1);
            assertThat(catalogue.reviewPolicy(owner, "team", "env", reset, EnvironmentCatalogue.PolicyAction.RESET,
                    "", "1", null).status()).isEqualTo(303);
            var history = catalogue.reviewPolicy(owner, "team", "env", null, null, "", "1", null).editor().history();
            assertThat(history.getFirst().reviewerGroupId()).isNull();
            assertThat(history.getLast().reviewerGroupId()).isEqualTo(group);
            assertThatThrownBy(() -> groups.change(owner, "team", attempt, group, revision + 1, ReviewerGroups.Action.DELETE, empty))
                    .isInstanceOfSatisfying(ReviewerGroups.Invalid.class, error -> assertThat(error.status).isEqualTo(409));
        }
    }

    @Test
    void staleGroupEditorCannotRestoreRemovedMembersOrDeleteTheGroup() throws Exception {
        try (var pg = new PostgreSQLContainer(POSTGRES_IMAGE)) {
            var owner = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
            var fixture = catalogueFixture(pg, owner);
            var scope = authorised(fixture.db(), fixture.connections(), owner, "team");
            when(scope.role()).thenReturn(ConnectionApi.Role.OWNER);
            var groups = fixture.groups();
            UUID attempt = groups.page(owner, "team", null).attempt();
            var original = new ReviewerGroups.Draft("Payments reviewers", "alice");
            groups.change(owner, "team", attempt, null, null, ReviewerGroups.Action.SAVE, original);
            UUID group = groups.page(owner, "team", null).groups().getFirst().id();
            long revision = groups.page(owner, "team", group).selected().revision();

            var current = new ReviewerGroups.Draft(original.label(), "");
            groups.change(owner, "team", attempt, group, revision, ReviewerGroups.Action.SAVE, current);

            var controller = new ReviewerGroupController(groups);
            for (String action : List.of("save", "delete")) {
                var response = new MockHttpServletResponse();
                var model = new ExtendedModelMap();
                assertThat(controller.change("team", attempt, group, revision, original.label(), original.memberIds(),
                        action, owner, model, response)).isEqualTo("reviewer-groups");
                assertThat(response.getStatus()).isEqualTo(409);
                assertThat(model.asMap()).containsEntry("revision", revision + 1).containsEntry("memberIds", "");
                assertThat(groups.page(owner, "team", group).selected().members()).isEmpty();
            }
        }
    }

    private record CatalogueFixture(JdbcTemplate db, OrganisationConnections connections, EnvironmentCatalogue catalogue, ReviewerGroups groups) {}

    private static CatalogueFixture catalogueFixture(PostgreSQLContainer pg, SottoIdentity actor) {
        pg.start();
        var source = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        source.setSchema("access");
        var db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var connections = mock(OrganisationConnections.class, withSettings().useConstructor(actor.issuer(), db, tx, null, null, false));
        doCallRealMethod().when(connections).lockActive(any());
        return new CatalogueFixture(db, connections, new EnvironmentCatalogue(connections, db, tx), new ReviewerGroups(connections, db, tx));
    }

    private static ConnectionApi.Membership authorised(JdbcTemplate db, OrganisationConnections connections, SottoIdentity actor,
            String org) {
        var scope = mock(ConnectionApi.Membership.class);
        when(scope.role()).thenReturn(ConnectionApi.Role.ADMIN);
        UUID attempt = UUID.randomUUID();
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, connection_id, active_attempt, key_id, credential)
                VALUES (?, ?, ?, ?, 'fixture', decode('00', 'hex'))
                """, actor.issuer(), org, UUID.randomUUID(), attempt);
        when(connections.requireMember(org, actor)).thenReturn(new OrganisationConnections.Member(actor.issuer(), org, attempt, scope));
        return scope;
    }
}
