package uk.co.getsotto.access.requests;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RequestReviewNavigationTest {
    private static final String ORG = "test-org";
    private static final String QUEUE = "/orgs/" + ORG + "/reviews";
    private static final URI ENVIRONMENT = URI.create("https://sotto.test/app/orgs/test-org/environments/env");
    private static final URI MEMBERS = URI.create("https://sotto.test/app/orgs/test-org/members");
    private final UUID id = UUID.randomUUID();
    private final String history = "/requests/" + id;
    private final AccessRequests requests = mock(AccessRequests.class);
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
        mvc = MockMvcBuilders.standaloneSetup(new RequestController(requests, null))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @CsvSource({"approve, APPROVE, Approved", "decline, DECLINE, Declined"})
    void reviewerCanReachTheQueueBeforeAndAfterDeciding(String action, AccessRequests.Action decision, String state)
            throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.detail(reviewer, id)).thenReturn(
                detail("Payments", "Pending", false), detail("Payments", state, false));
        when(requests.queue(reviewer, ORG, 1)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        assertThat(page(history)).contains(queueLink());
        var redirect = mvc.perform(post(history + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", action))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", history))
                .andReturn().getResponse();
        verify(requests).act(reviewer, id, decision);

        var decided = page(redirect.getHeader("Location"));
        assertThat(decided).contains(queueLink()).doesNotContain("Approve request", "Decline request");
        if (decision == AccessRequests.Action.APPROVE) {
            assertThat(decided).contains("href=\"" + ENVIRONMENT + "\">Open environment in Sotto</a>");
        }
        assertThat(page(QUEUE)).contains("<h1>Review queue</h1>");
        verify(requests).queue(reviewer, ORG, 1);
    }

    @Test
    void reviewQueueLinksIdentifyTheRequesterWhenEnvironmentLabelsMatch() throws Exception {
        var reviewer = signIn("reviewer");
        var otherId = UUID.randomUUID();
        var entries = List.of(
                new AccessRequests.QueueEntry(id, "Staging", "member-alex", Instant.EPOCH),
                new AccessRequests.QueueEntry(otherId, "Staging", "member-sam", Instant.EPOCH));
        when(requests.queue(reviewer, ORG, 1)).thenReturn(new AccessRequests.QueuePage(entries, false, true));

        assertThat(page(QUEUE))
                .containsPattern("<a href=\"" + history + "\"\\s+aria-label=\"Staging, requested by member-alex\">Staging</a>")
                .containsPattern("<a href=\"/requests/" + otherId + "\"\\s+aria-label=\"Staging, requested by member-sam\">Staging</a>");
    }

    @ParameterizedTest
    @CsvSource({
            "Payments staging, Payments staging",
            "Reporting & <Archive>, Reporting &amp; &lt;Archive&gt;"
    })
    void requestHistoryTitleUsesTheEnvironmentLabel(String label, String escapedLabel) throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.detail(reviewer, id)).thenReturn(detail(label, "Pending", false));

        assertThat(page(history)).contains(
                "<title>" + escapedLabel + " · Request history · Sotto Access</title>",
                "<h1>" + escapedLabel + "</h1>");
    }

    @Test
    void requestReasonExposesOnlyCurrentValidationFeedback() throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/env";
        var reason = "a".repeat(501);
        var error = "Use up to 500 characters of plain text for the reason.";
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, "env", reason)).thenReturn(requestableEnvironment(error));

        assertThat(page(path))
                .contains("<small id=\"reason-help\">")
                .containsPattern("<textarea[^>]*aria-describedby=\"reason-help\"[^>]*>")
                .doesNotContain("aria-invalid=", "id=\"reason-error\"");

        var rejected = mvc.perform(post(path + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", reason))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(rejected)
                .contains("<p id=\"reason-error\" role=\"alert\">" + error + "</p>", "<small id=\"reason-help\">")
                .containsPattern("<textarea[^>]*aria-describedby=\"reason-error reason-help\""
                        + "[^>]*aria-invalid=\"true\"[^>]*>" + reason + "</textarea>");
    }

    @Test
    void publishedEnvironmentOffersItsCanonicalLinkEvenAfterRejectedSubmission() throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/env";
        var reason = "a".repeat(501);
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, "env", reason))
                .thenReturn(requestableEnvironment("Use up to 500 characters of plain text for the reason."));

        var rejected = mvc.perform(post(path + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", reason))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        var manualCopy = "Open the link and copy its address from the browser address bar.";
        for (var rendered : List.of(page(path), rejected)) {
            assertThat(rendered).contains(
                    "src=\"/js/request-link.js\"",
                    "id=\"copy-environment\" type=\"button\" hidden",
                    "data-copy-path=\"" + path + "\"",
                    "Copy environment link</button>",
                    "<span id=\"copy-result\" role=\"status\"></span>",
                    "href=\"" + path + "\">published environment</a>",
                    "<noscript>" + manualCopy + "</noscript>")
                    .containsOnlyOnce(manualCopy);
        }
    }

    @Test
    void requesterDoesNotSeeTheReviewQueueLink() throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenReturn(detail("Payments", "Pending", true));
        when(requests.queue(requester, ORG, 1)).thenThrow(new AccessDeniedException("reviewer required"));

        assertThat(page(history)).doesNotContain("Review queue", QUEUE);
        mvc.perform(get(QUEUE)).andExpect(status().isForbidden());
    }

    private static SottoIdentity signIn(String user) {
        var identity = new SottoIdentity("https://sotto.test/integrations/access/oidc", user);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(identity, null, List.of()));
        return identity;
    }

    private static AccessRequests.Page requestableEnvironment(String problem) {
        return new AccessRequests.Page("Payments", null, false, true, ENVIRONMENT, MEMBERS, problem, true);
    }

    private static AccessRequests.Detail detail(String label, String state, boolean mine) {
        return new AccessRequests.Detail(new AccessRequests.Request(label, "requester", null, state),
                List.of(new AccessRequests.Event(state, "requester", Instant.EPOCH, null)), mine, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG);
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static String queueLink() {
        return "href=\"" + QUEUE + "\">Review queue</a>";
    }
}
