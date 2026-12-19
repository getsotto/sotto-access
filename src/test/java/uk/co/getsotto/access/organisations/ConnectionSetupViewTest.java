package uk.co.getsotto.access.organisations;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.sotto.SottoClient.Failure;
import uk.co.getsotto.access.sotto.SottoClient.Kind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConnectionSetupViewTest {
    private static final String CODE = "one-time-fixture-code";
    private final OrganisationConnections connections = mock(OrganisationConnections.class);
    private MockMvc mvc;

    @BeforeEach
    void configureViews() {
        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        mvc = MockMvcBuilders.standaloneSetup(new ConnectionController(connections))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views).build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void organisationConnectionCheckCanBeRetriedAfterADatabaseOutage() throws Exception {
        var actor = new SottoIdentity("https://sotto.test/integrations/access/oidc", "member");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        var path = "/orgs/team/connection";
        var session = new MockHttpSession();
        var failure = new CannotGetJdbcConnectionException("fixture database connection failure");
        when(connections.forMember("team", actor)).thenCallRealMethod();
        when(connections.requireMember("team", actor)).thenThrow(failure)
                .thenReturn(new OrganisationConnections.Member(actor.issuer(), "team", UUID.randomUUID(), null));

        var unavailable = mvc.perform(get(path).session(session)).andExpect(status().isServiceUnavailable())
                .andReturn().getResponse().getContentAsString();
        assertThat(unavailable).contains("The connection is temporarily unavailable.",
                "<a href=\"\">Retry connection check</a>")
                .doesNotContain("Requestable environments", failure.getMessage());

        var recovered = mvc.perform(get(path).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(recovered).contains("Connected to Sotto.",
        "<title>Organisation connection · team · Sotto Access</title>",
        "href=\"/orgs/team/environments\">Requestable environments</a>")
        .doesNotContain("Retry connection check");
    }

    @ParameterizedTest
    @MethodSource("unavailableFailures")
    void reportsServiceUnavailableWithSetupRecoveryGuidance(Exception failure) throws Exception {
        when(connections.stage(CODE)).thenThrow(failure);

        var html = mvc.perform(post("/access/setup").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("code", CODE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Location"))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("The connection is temporarily unavailable.",
        "<title>Organisation connection · Sotto Access</title>",
        "Open the setup link from Sotto again. If it has expired, start a fresh setup there.")
        .doesNotContain("Retry setup", CODE, failure.getMessage());
        verify(connections).stage(CODE);
        verifyNoMoreInteractions(connections);
    }

    @Test
    void anExpiredAttemptStillShowsRestartGuidance() throws Exception {
        var expired = upstreamFailure(Kind.CONFLICT, "access_attempt_expired");
        when(connections.stage(CODE)).thenThrow(expired);

        var html = mvc.perform(post("/access/setup").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("code", CODE))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("This setup has ended.", "start again in Sotto.")
                .doesNotContain("The connection is temporarily unavailable.", CODE);
    }

    @Test
    void retryingAnEvictedBrowserReceiptReturnsNotFound() throws Exception {
        var session = new MockHttpSession();
        var first = new OrganisationConnections.Attempt("team", UUID.randomUUID());
        var receipt = "/access/setup/results/" + first.id();
        when(connections.stage(CODE)).thenReturn(first);
        when(connections.resume(any())).thenReturn(OrganisationConnections.State.UNAVAILABLE);
        mvc.perform(post("/access/setup").session(session).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("code", CODE))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", receipt));
        var earlier = mvc.perform(get(receipt).session(session))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(earlier).contains("Retry setup",
        "<title>Organisation connection · team · Sotto Access</title>");

        for (int i = 1; i <= 8; i++) {
            var code = CODE + "-" + i;
            when(connections.stage(code)).thenReturn(new OrganisationConnections.Attempt("team", UUID.randomUUID()));
            mvc.perform(post("/access/setup").session(session).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .param("code", code))
                    .andExpect(status().isSeeOther());
        }

        mvc.perform(get(receipt).session(session)).andExpect(status().isNotFound());
        var html = mvc.perform(post("/access/setup/retry").session(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("id", first.id().toString()))
                .andExpect(status().isNotFound()).andExpect(header().doesNotExist("Location"))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("This setup has ended.", "start again in Sotto.")
                .doesNotContain("Retry setup");
        verify(connections).resume(first);
    }

    private static Stream<Exception> unavailableFailures() {
        return Stream.of(new DataAccessResourceFailureException("fixture write failure"),
                new CannotCreateTransactionException("fixture transaction failure"),
                upstreamFailure(Kind.TIMEOUT, null), upstreamFailure(Kind.UNAVAILABLE, null));
    }

    private static Failure upstreamFailure(Kind kind, String code) {
        var failure = mock(Failure.class);
        when(failure.kind()).thenReturn(kind);
        when(failure.code()).thenReturn(code);
        when(failure.getMessage()).thenReturn("fixture upstream failure");
        return failure;
    }
}
