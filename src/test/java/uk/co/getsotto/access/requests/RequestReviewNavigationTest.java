package uk.co.getsotto.access.requests;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.util.HtmlUtils;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.environments.CatalogueViewFixture;
import uk.co.getsotto.access.environments.EnvironmentCatalogue;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RequestReviewNavigationTest {
    private static final String ORG = "test-org";
    private static final String QUEUE = "/orgs/" + ORG + "/reviews";
    private static final String AWAITING_GRANT = QUEUE + "/awaiting-grant";
    private static final String NEXT_REVIEW = QUEUE + "/next";
    private static final String REVIEW_NEXT_LABEL = "Review next pending request";
    private static final String STALE_REVIEW_NOTICE = "Access skipped your decision because the request had already changed.";
    private static final String STALE_WITHDRAWAL_NOTICE = "Access skipped your withdrawal because the request had already changed.";
    private static final URI ENVIRONMENT = URI.create("https://sotto.test/app/orgs/test-org/environments/env");
    private static final URI MEMBERS = URI.create("https://sotto.test/app/orgs/test-org/members");
    private final UUID id = UUID.randomUUID();
    private final String history = "/requests/" + id;
    private final AccessRequests requests = mock(AccessRequests.class);
    private final EnvironmentUnpublication unpublication = mock(EnvironmentUnpublication.class);
    private MockMvc mvc;

    @BeforeEach
    void configureViews() {
        mvc = views(new RequestController(requests, unpublication));
    }

    private static MockMvc views(Object... controllers) {
        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        var mvc = MockMvcBuilders.standaloneSetup(controllers)
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
        return mvc;
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void dashboardLinksToExistingWorkflowPagesAndHidesReviewerSectionsWhenPaused() throws Exception {
        var reviewer = signIn("reviewer");
        var own = new AccessRequests.Outstanding(1, 0);
        when(requests.dashboard(reviewer, ORG)).thenReturn(
                new AccessRequests.Dashboard(own, new AccessRequests.Outstanding(2, 1),
                        List.of(new AccessRequests.Activity(id, "Development", "Fulfilled", Instant.EPOCH)), false),
                new AccessRequests.Dashboard(own, null, List.of(), true));
        String dashboard = "/orgs/" + ORG + "/dashboard";
        var page = mvc.perform(get(dashboard)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Organisation " + ORG, "href=\"" + QUEUE + "\"",
                "href=\"" + AWAITING_GRANT + "\"", "href=\"" + history + "\"",
                "Review queue (2 pending)", "Grant confirmed", "UTC", "Open My requests (1 pending, 0 awaiting grant)");
        var paused = mvc.perform(get(dashboard)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(paused).contains("Reviews paused", "Open My requests").doesNotContain("Review queue", "Recent request activity");
    }

    @Test
    void requesterCanFindADeclinedRequestAfterLosingItsLink() throws Exception {
        var requester = signIn("requester");
        var entry = new AccessRequests.OwnEntry(id, "Development", "env-two", "Declined", Instant.EPOCH);
        when(requests.ownRequests(requester, ORG, 2, true))
                .thenReturn(new AccessRequests.OwnPage(List.of(entry), true));
        var page = mvc.perform(get("/orgs/" + ORG + "/my-requests/completed").param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains(history, "Development (env-two)", "Declined",
                "completed?page=1", "completed?page=3");
    }

    @ParameterizedTest
    @CsvSource({"/my-requests, 1, ''", "/my-requests, 2, ?page=2",
            "/my-requests/completed, 1, ''", "/my-requests/completed, 2, ?page=2"})
    void requesterReturnsToTheSameMyRequestsListAndPage(String list, int listPage, String pageQuery) throws Exception {
        var requester = signIn("requester");
        boolean completed = list.endsWith("completed");
        var entry = new AccessRequests.OwnEntry(id, "Development", "env-two", completed ? "Declined" : "Pending",
                Instant.EPOCH);
        when(requests.ownRequests(requester, ORG, listPage, completed))
                .thenReturn(new AccessRequests.OwnPage(List.of(entry), true));
        when(requests.detail(requester, id)).thenReturn(detail("Development", entry.state(), true));
        var listPath = "/orgs/" + ORG + list;

        var listing = page(listPath + pageQuery);
        var requestPath = HtmlUtils.htmlUnescape(firstHref(listing, "Development \\(env-two\\)"));
        assertThat(requestPath).startsWith(history);
        var detailPage = page(requestPath);
        assertThat(HtmlUtils.htmlUnescape(firstHref(detailPage, "My requests"))).isEqualTo(listPath + pageQuery);
        assertThat(detailPage).contains("id=\"direct-request-link\" href=\"" + history + "\"");
    }

    @Test
    void directRequestLinkStillReturnsToMyRequests() throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenReturn(detail("Development", "Declined", true));

        assertThat(firstHref(page(history), "My requests")).isEqualTo("/orgs/" + ORG + "/my-requests");
    }

    @ParameterizedTest
    @ValueSource(strings = {"?openPage=0", "?completedPage=0", "?openPage=2&completedPage=2"})
    void requestHistoryRejectsAnInvalidMyRequestsPage(String query) throws Exception {
        signIn("requester");
        mvc.perform(get(URI.create(history + query))).andExpect(status().isBadRequest());
    }

    private static String firstHref(String page, String text) {
        var link = Pattern.compile("<a[^>]*href=\"([^\"]*)\"[^>]*>\\s*" + text + "\\s*</a>").matcher(page);
        assertThat(link.find()).as("link %s", text).isTrue();
        return link.group(1);
    }

    @ParameterizedTest
    @CsvSource({
            "approve, APPROVE, Approved, 1",
            "decline, DECLINE, Declined, 1",
            "approve, APPROVE, Approved, 2",
            "decline, DECLINE, Declined, 2"
    })
    void reviewerCanReturnToTheQueuePageBeforeAndAfterDeciding(String action, AccessRequests.Action decision,
            String state, int queuePage) throws Exception {
        var reviewer = signIn("reviewer");
        var pageQuery = queuePage > 1 ? "?page=" + queuePage : "";
        var queuePath = QUEUE + pageQuery;
        var requestPath = history + pageQuery;
        var actionPath = history + "/actions" + pageQuery;
        var queueLink = "href=\"" + queuePath + "\">Review queue</a>";
        when(requests.detail(reviewer, id)).thenReturn(
                detail("Payments", "Pending", false), detail("Payments", state, false));
        when(requests.act(reviewer, id, decision, null)).thenReturn(true);
        when(requests.queue(reviewer, ORG, queuePage)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        var pending = page(requestPath);
        assertThat(pending).contains(queueLink).doesNotContain(REVIEW_NEXT_LABEL);
        if (queuePage > 1) {
            assertThat(pending).contains("action=\"" + actionPath + "\"");
        }
        var redirect = mvc.perform(post(actionPath).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", action))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", requestPath))
                .andReturn().getResponse();
        verify(requests).act(reviewer, id, decision, null);

        var decided = page(redirect.getHeader("Location"));
        assertThat(decided).contains(queueLink).doesNotContain("Approve request", "Decline request", "Decline note",
                "Open published environment", STALE_REVIEW_NOTICE);
        assertThat(link(decided, REVIEW_NEXT_LABEL)).isEqualTo(NEXT_REVIEW);
        if (decision == AccessRequests.Action.APPROVE) {
            assertThat(decided).contains("href=\"" + ENVIRONMENT + "\">Open environment in Sotto</a>");
        }
        assertThat(page(queuePath)).contains("<h1>Review queue</h1>");
        verify(requests).queue(reviewer, ORG, queuePage);
    }

    @Test
    void continuingUsesTheOldestRequestStillPendingAtTheTimeOfTheClick() throws Exception {
        var reviewer = signIn("reviewer");
        var alreadyHandled = new AccessRequests.QueueEntry(UUID.randomUUID(), "Billing", "alex", Instant.EPOCH, null);
        var next = new AccessRequests.QueueEntry(UUID.randomUUID(), "Reporting", "sam", Instant.EPOCH.plusSeconds(1), null);
        var later = new AccessRequests.QueueEntry(UUID.randomUUID(), "Releases", "lee", Instant.EPOCH.plusSeconds(2), null);
        when(requests.detail(reviewer, id)).thenReturn(detail("Payments", "Declined", false));
        when(requests.queue(reviewer, ORG, 1))
                .thenReturn(new AccessRequests.QueuePage(List.of(alreadyHandled, next, later), false, true));

        var destination = link(page(history + "?page=2"), REVIEW_NEXT_LABEL);
        verify(requests, never()).queue(reviewer, ORG, 1);
        when(requests.queue(reviewer, ORG, 1))
                .thenReturn(new AccessRequests.QueuePage(List.of(next, later), false, true));
        when(requests.detail(reviewer, next.id())).thenReturn(detail("Reporting", "Pending", false));

        var selected = mvc.perform(get(destination))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/requests/" + next.id()))
                .andReturn().getResponse().getHeader("Location");
        assertThat(page(selected)).contains("<h1>Reporting</h1>", "<dd>Pending</dd>", "Approve request", "Decline request")
                .contains("href=\"" + QUEUE + "\">Review queue</a>").doesNotContain(REVIEW_NEXT_LABEL);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void continuingReturnsToTheQueueWhenThereIsNothingToReview(boolean reviewAllowed) throws Exception {
        var reviewer = signIn("reviewer");
        var entries = reviewAllowed ? List.<AccessRequests.QueueEntry>of()
                : List.of(new AccessRequests.QueueEntry(UUID.randomUUID(), "Reporting", "sam", Instant.EPOCH, null));
        var queue = new AccessRequests.QueuePage(entries, false, reviewAllowed);
        when(requests.queue(reviewer, ORG, 1)).thenReturn(queue);

        var destination = mvc.perform(get(NEXT_REVIEW))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", QUEUE))
                .andReturn().getResponse().getHeader("Location");
        assertThat(page(destination)).contains("<h1>Review queue</h1>",
                reviewAllowed ? "No pending requests to review on this page." : "Review actions are unavailable.");
    }

    @Test
    void requestFromTheSecondReviewPageOffersADirectLinkWithoutJavascript() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.detail(reviewer, id)).thenReturn(detail("Payments", "Pending", false));

        var rendered = page(history + "?page=2");

        assertThat(rendered).contains(
                "<a id=\"direct-request-link\" href=\"" + history + "\">direct request link</a>",
                "<noscript>Copy the address of the direct request link above to share the request.</noscript>",
                "href=\"" + QUEUE + "?page=2\">Review queue</a>");
    }

    @Test
    void theDeclineFormOffersAnOptionalNoteAndNamesItsAudience() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.detail(reviewer, id)).thenReturn(detail("Payments", "Pending", false));

        var html = page(history + "?page=2");
        var forms = Pattern.compile("<form[^>]*action=\"" + Pattern.quote(history + "/actions?page=2") + "\"[^>]*>(.*?)</form>",
                Pattern.DOTALL).matcher(html);
        assertThat(forms.find()).as("approval form").isTrue();
        assertThat(forms.group(1)).contains("Approve request").doesNotContain("declineNote");
        assertThat(forms.find()).as("decline form").isTrue();
        assertThat(forms.group(1)).contains("Decline note (optional)", "The requester will see this note",
                "name=\"declineNote\"", "Decline request");
    }

    @Test
    void theRequesterSeesTheDeclineNoteAsPlainTextAlongsideTheDecision() throws Exception {
        var reviewer = signIn("reviewer");
        var note = "Please use <staging> for this test.";
        when(requests.act(reviewer, id, AccessRequests.Action.DECLINE, note)).thenReturn(true);

        mvc.perform(post(history + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "decline").param("declineNote", note))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", history));
        verify(requests).act(reviewer, id, AccessRequests.Action.DECLINE, note);

        var requester = signIn("requester");
        var events = List.of(new AccessRequests.Event("Pending", "requester", Instant.EPOCH, null, null),
                new AccessRequests.Event("Declined", "reviewer", Instant.EPOCH.plusSeconds(1), null, note));
        when(requests.detail(requester, id)).thenReturn(new AccessRequests.Detail(
                new AccessRequests.Request("Payments", "requester", "Test the deployment", "Declined"), events, true, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env"));

        assertThat(page(history)).containsSubsequence("<dt>Reason for requesting access</dt>",
                "<dd class=\"reason\">Test the deployment</dd>", "<strong>Declined</strong>", "<span>reviewer</span>",
                "<p>Decline note</p>", "Please use &lt;staging&gt; for this test.")
                .doesNotContain(note, "name=\"declineNote\"");
    }

    @Test
    void anInvalidDeclineNoteKeepsTheDraftAndTheReviewQueuePage() throws Exception {
        var reviewer = signIn("reviewer");
        String note = "x".repeat(501);
        when(requests.act(reviewer, id, AccessRequests.Action.DECLINE, note)).thenThrow(new AccessRequests.InvalidDeclineNote());
        when(requests.detail(reviewer, id)).thenReturn(detail("Payments", "Pending", false));

        var html = mvc.perform(post(history + "/actions?page=2").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "decline").param("declineNote", note))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<dd>Pending</dd>", "href=\"" + QUEUE + "?page=2\">Review queue</a>",
                "<p id=\"decline-note-error\" role=\"alert\">Use up to 500 characters of plain text for the decline note.</p>",
                "aria-describedby=\"decline-note-error decline-note-help\"", "aria-invalid=\"true\"", note + "</textarea>");
    }

    @Test
    void anApprovalFromAnOldTabExplainsTheRecordedDeclineOnce() throws Exception {
        var reviewer = signIn("reviewer");
        var session = new MockHttpSession();
        var requestPath = history + "?page=2";
        var actionPath = history + "/actions?page=2";
        var pending = detail("Payments", "Pending", false);
        var declined = detail("Payments", "Declined", false);
        when(requests.detail(reviewer, id)).thenReturn(pending, pending, declined);
        when(requests.act(reviewer, id, AccessRequests.Action.DECLINE, null)).thenReturn(true);
        when(requests.act(reviewer, id, AccessRequests.Action.APPROVE, null)).thenReturn(false);

        for (int tab = 0; tab < 2; tab++) {
            var html = mvc.perform(get(requestPath).session(session)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(html).contains("Approve request", "Decline request");
        }

        mvc.perform(post(actionPath).session(session).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "decline"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));
        mvc.perform(post(actionPath).session(session).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "approve"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));

        var result = mvc.perform(get(requestPath).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(result).contains(STALE_REVIEW_NOTICE, "<dd>Declined</dd>", "<strong>Declined</strong>",
                "href=\"" + QUEUE + "?page=2\">Review queue</a>");
        var revisited = mvc.perform(get(requestPath).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(revisited).contains("<dd>Declined</dd>").doesNotContain(STALE_REVIEW_NOTICE);
    }

    @ParameterizedTest
    @CsvSource({"true, Withdrawn", "false, Declined"})
    void withdrawalOnlyShowsANoticeWhenTheRequestHasAlreadyChanged(boolean applied, String state) throws Exception {
        var requester = signIn("requester");
        var session = new MockHttpSession();
        when(requests.detail(requester, id)).thenReturn(detail("Payments", "Pending", true), detail("Payments", state, true));
        when(requests.act(requester, id, AccessRequests.Action.WITHDRAW, null)).thenReturn(applied);

        var pending = mvc.perform(get(history).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(pending).contains("Withdraw request").doesNotContain(STALE_WITHDRAWAL_NOTICE);
        mvc.perform(post(history + "/actions").session(session).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "withdraw"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", history));

        var result = mvc.perform(get(history).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(result).contains("<dd>" + state + "</dd>", "<strong>" + state + "</strong>",
                "href=\"/orgs/" + ORG + "/environments\">Requestable environments</a>")
                .doesNotContain(STALE_REVIEW_NOTICE);
        if (applied) {
            assertThat(result).doesNotContain(STALE_WITHDRAWAL_NOTICE);
        } else {
            assertThat(result).contains("<p role=\"status\">" + STALE_WITHDRAWAL_NOTICE + "</p>");
        }
        var revisited = mvc.perform(get(history).session(session)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(revisited).doesNotContain(STALE_WITHDRAWAL_NOTICE);
    }

    @Test
    void missingRequestHistoryKeepsTheGenericExplanation() throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenThrow(new AccessRequests.Missing());

        var html = mvc.perform(get(history))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Request history · Sotto Access</title>", "<h1>Request history</h1>",
                "This page is unavailable.").doesNotContain("Return to catalogue");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableReviewQueueOffersToRetryTheRead(boolean databaseOutage) throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.queue(reviewer, ORG, 2)).thenThrow(outage(databaseOutage));

        var html = mvc.perform(get(QUEUE + "?page=2"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Review queue · test-org · Sotto Access</title>", "<h1>Review queue</h1>",
                "Organisation: <span>test-org</span>",
                unavailableMessage(databaseOutage), "<a href=\"\">Retry this page</a>");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnavailableRequestOffersToRetryTheRead(boolean databaseOutage) throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.detail(reviewer, id)).thenThrow(outage(databaseOutage))
                .thenReturn(detail("Payments", "Pending", false));

        var html = mvc.perform(get(history + "?page=2"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Request history · Sotto Access</title>", "<h1>Request history</h1>",
                unavailableMessage(databaseOutage), "<a href=\"\">Retry this page</a>");
        assertThat(page(history + "?page=2")).contains("<h1>Payments</h1>",
                "href=\"" + QUEUE + "?page=2\">Review queue</a>");
    }

    @ParameterizedTest
    @CsvSource({"approve, APPROVE, reviewer, '?page=2', false", "withdraw, WITHDRAW, requester, '', false",
            "approve, APPROVE, reviewer, '?page=2', true", "withdraw, WITHDRAW, requester, '', true"})
    void anUnavailableActionLinksBackToTheRequest(String action, AccessRequests.Action decision, String user,
            String pageQuery, boolean databaseOutage) throws Exception {
        var actor = signIn(user);
        doThrow(outage(databaseOutage)).when(requests).act(actor, id, decision, null);

        var html = mvc.perform(post(history + "/actions" + pageQuery).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", action))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Request history · Sotto Access</title>", "<h1>Request history</h1>",
                "href=\"" + history + pageQuery + "\">Return to request</a>", "Sotto Access home", unavailableMessage(databaseOutage))
                .doesNotContain("Retry this page");
    }

    @Test
    void unpublicationPreviewOutageNamesTheActionAndOffersToRetry() throws Exception {
        var owner = signIn("owner");
        when(unpublication.preview(owner, ORG, "env")).thenThrow(outage(true));

        var html = mvc.perform(get("/orgs/" + ORG + "/environments/env/unpublish?page=2&q=staging"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Unpublish environment · Sotto Access</title>",
                "<h1>Unpublish environment</h1>", unavailableMessage(true), "Retry this page");
    }

    @Test
    void unpublicationPreviewCarriesTheCataloguePage() throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish";
        when(unpublication.preview(owner, ORG, "env")).thenReturn(new EnvironmentUnpublication.Preview("Payments", 1, 0, 0));

        assertThat(page(preview + "?page=2"))
                .contains("href=\"" + catalogue + "?page=2\">Cancel</a>", "action=\"" + preview + "?page=2\"");
        assertThat(page(preview)).contains("href=\"" + catalogue + "?page=1\">Cancel</a>");
    }

    @Test
    void unpublicationReturnsToTheFilteredCatalogue() throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var entries = List.of(new EnvironmentCatalogue.Environment("env", "Payments + staging"));
        var result = new EnvironmentCatalogue.Page(entries, true, true, true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(2, result), "Payments + staging"));
        when(unpublication.preview(owner, ORG, "env"))
                .thenReturn(new EnvironmentUnpublication.Preview("Payments + staging", 7, 0, 0));

        var query = "?page=2&q=Payments%20%2B%20staging";
        var destination = catalogue + query;
        var preview = link(page(destination), "Unpublish");
        assertThat(preview).isEqualTo(catalogue + "/env/unpublish" + query);
        var confirmation = page(preview);
        assertThat(link(confirmation, "Cancel")).isEqualTo(destination);
        assertThat(formAction(confirmation)).isEqualTo(preview);

        mvc.perform(post(URI.create(formAction(confirmation))).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", destination))
                .andExpect(flash().attribute("unpublished", true));
        verify(unpublication).confirm(owner, ORG, "env", 7L);
    }

    @Test
    void unpublicationPreviewsDistinguishEnvironmentsWithTheSameLabel() throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var live = "payments-live";
        var test = "payments-test-" + "t".repeat(114);
        var preview = new EnvironmentUnpublication.Preview("Payments", 1, 0, 0);
        when(unpublication.preview(owner, ORG, live)).thenReturn(preview);
        when(unpublication.preview(owner, ORG, test)).thenReturn(preview);

        for (var environment : List.of(live, test)) {
            var target = catalogue + "/" + environment + "/unpublish?page=2";
            assertThat(page(target)).containsSubsequence("<h1>Unpublish Payments?</h1>",
                    "<dt>Sotto environment ID</dt>", ">" + environment + "</dd>",
                    "action=\"" + target + "\"", "Confirm unpublication</button>");
        }
    }

    @ParameterizedTest
    @CsvSource({"1, false, false", "2, false, false", "2, true, true"})
    void unavailableUnpublicationLetsTheOwnerReopenThePreview(int cataloguePage, boolean databaseOutage, boolean filtered)
            throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish";
        var query = "?page=" + cataloguePage + (filtered ? "&q=Payments%20%2B%20staging" : "");
        doThrow(outage(databaseOutage)).when(unpublication).confirm(owner, ORG, "env", 7L);
        when(unpublication.preview(owner, ORG, "env")).thenReturn(new EnvironmentUnpublication.Preview("Payments", 8, 3, 1));

        var html = mvc.perform(post(URI.create(preview + query)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains(unavailableMessage(databaseOutage), "Sotto Access home")
                .doesNotContain("Retry this page", "Confirm unpublication");

        var recovery = link(html, "Return to unpublication preview");
        assertThat(recovery).isEqualTo(preview + query);
        var recovered = page(recovery);
        assertThat(recovered).contains("name=\"version\" value=\"8\"", "<dt>Pending requests</dt><dd>3</dd>");
        assertThat(link(recovered, "Cancel")).isEqualTo(catalogue + query);
        verify(unpublication).confirm(owner, ORG, "env", 7L);
        verify(unpublication).preview(owner, ORG, "env");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aStaleUnpublicationPreviewLinksBackToTheCatalogue(int cataloguePage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish?page=" + cataloguePage;
        var remaining = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), true, true, true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(cataloguePage, remaining)));
        when(unpublication.preview(owner, ORG, "env")).thenThrow(new AccessRequests.Missing());

        var html = mvc.perform(get(preview)).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        var recovery = link(html, "Return to catalogue");
        assertThat(recovery).isEqualTo(catalogue + (cataloguePage > 1 ? "?page=" + cataloguePage : ""));
        assertThat(html).contains("<h1>Unpublish environment</h1>", "This page is unavailable.")
                .doesNotContain("Confirm unpublication");
        assertThat(page(recovery)).contains(">Staging (staging)</a>");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aStaleUnpublicationConfirmationLinksBackToTheCatalogue(int cataloguePage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var search = "Payments + staging";
        var encodedSearch = "q=Payments%20%2B%20staging";
        var preview = catalogue + "/env/unpublish?page=" + cataloguePage + "&" + encodedSearch;
        var publishedAgain = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("env", "Payments")), true, true, true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(cataloguePage, publishedAgain), search));
        when(unpublication.preview(owner, ORG, "env")).thenReturn(
                new EnvironmentUnpublication.Preview("Payments", 7, 0, 0),
                new EnvironmentUnpublication.Preview("Payments", 8, 1, 0));
        doThrow(new AccessRequests.Missing()).when(unpublication).confirm(owner, ORG, "env", 7L);
        assertThat(page(preview)).contains("name=\"version\" value=\"7\"");

        var html = mvc.perform(post(URI.create(preview)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isNotFound()).andExpect(flash().attributeCount(0))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("This page is unavailable.", "Sotto Access home")
                .doesNotContain("Retry this page", "Confirm unpublication", "Unpublish Payments?");

        var recovery = link(html, "Return to catalogue");
        var query = cataloguePage > 1 ? "?page=" + cataloguePage + "&" + encodedSearch : "?" + encodedSearch;
        assertThat(recovery).isEqualTo(catalogue + query);
        assertThat(link(page(recovery), "Unpublish")).isEqualTo(catalogue + "/env/unpublish" + query);
        assertThat(page(preview)).contains("name=\"version\" value=\"8\"");
        verify(unpublication).confirm(owner, ORG, "env", 7L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?page=2"})
    void confirmingUnpublicationReturnsToTheCataloguePage(String pageQuery) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish";

        mvc.perform(post(preview + pageQuery).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", catalogue + pageQuery))
                .andExpect(flash().attribute("unpublished", true));
        verify(unpublication).confirm(owner, ORG, "env", 7L);
    }

    @Test
    void reviewQueueOffersTheAwaitingGrantView() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.queue(reviewer, ORG, 1)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        var pending = page(QUEUE);
        assertThat(link(pending, "Awaiting grant")).isEqualTo(AWAITING_GRANT);
        assertThat(pending).contains("href=\"" + QUEUE + "\" aria-current=\"page\">Pending requests</a>");
    }

    @ParameterizedTest
    @CsvSource({"orchard, false", "quayside, false", "orchard, true", "quayside, true"})
    void reviewQueueNamesTheRequestedOrganisationInTitleAndOnPage(String org, boolean awaitingGrant) throws Exception {
        var reviewer = signIn("reviewer");
        var queuePage = new AccessRequests.QueuePage(List.of(), false, true);
        when(requests.queue(reviewer, org, 1)).thenReturn(queuePage);
        when(requests.awaitingGrant(reviewer, org, 1)).thenReturn(queuePage);

        var path = "/orgs/" + org + "/reviews" + (awaitingGrant ? "/awaiting-grant" : "");
        var rendered = page(path);
        var heading = awaitingGrant ? "Awaiting grant" : "Review queue";
        assertThat(rendered).contains(
                "<title>" + heading + " · " + org + " · Sotto Access</title>",
                "<h1>" + heading + "</h1>",
                "Organisation: <span>" + org + "</span>");
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, AWAITING_GRANT})
    void populatedReviewQueuesRenderUtcWithAnOptionalLocalTimeControl(String path) throws Exception {
        var reviewer = signIn("reviewer");
        var submitted = Instant.parse("2026-12-09T00:15:00.123456Z");
        var approved = Instant.parse("2026-12-10T16:30:00Z");
        var entry = new AccessRequests.QueueEntry(id, "Payments", "member-alex", submitted,
                path.equals(AWAITING_GRANT) ? approved : null);
        var queuePage = new AccessRequests.QueuePage(List.of(entry), false, true);
        when(requests.queue(reviewer, ORG, 1)).thenReturn(queuePage);
        when(requests.awaitingGrant(reviewer, ORG, 1)).thenReturn(queuePage);

        var rendered = page(path);
        if (path.equals(AWAITING_GRANT)) {
            assertThat(rendered).contains(
                    "Submitted <time datetime=\"" + submitted + "\">9 Dec 2026, 00:15 UTC</time>",
                    "Approved <time datetime=\"" + approved + "\">10 Dec 2026, 16:30 UTC</time>");
        } else {
            assertThat(rendered).doesNotContain("Submitted <time", "Approved <time");
        }
        assertThat(rendered).contains(
                "<time datetime=\"" + submitted + "\">9 Dec 2026, 00:15 UTC</time>",
                "src=\"/js/request-history-time.js\"", "<label id=\"request-time-zone\" hidden>",
                "<input type=\"checkbox\" autocomplete=\"off\"> Show local time");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void awaitingGrantHistoryReturnsToThePageItCameFrom(int grantPage) throws Exception {
        var reviewer = signIn("reviewer");
        var entry = new AccessRequests.QueueEntry(id, "Payments", "member-alex", Instant.EPOCH, null);
        when(requests.awaitingGrant(reviewer, ORG, grantPage))
                .thenReturn(new AccessRequests.QueuePage(List.of(entry), true, false));
        when(requests.detail(reviewer, id)).thenReturn(
                detail("Payments", "Approved", false), detail("Payments", "Fulfilled", false));

        var source = AWAITING_GRANT + (grantPage > 1 ? "?page=" + grantPage : "");
        var destination = history + "?awaitingGrantPage=" + grantPage;
        var list = page(source);
        assertThat(list).contains(
                "<h1>Awaiting grant</h1>",
                "href=\"" + AWAITING_GRANT + "\" aria-current=\"page\">Awaiting grant</a>",
                "href=\"" + QUEUE + "\">Pending requests</a>",
                "href=\"" + AWAITING_GRANT + "?page=" + (grantPage + 1) + "\">Next page</a>",
                "Review actions are unavailable.").containsPattern("<a href=\"" + Pattern.quote(destination)
                        + "\"\\s+aria-label=\"Payments, requested by member-alex\">Payments</a>");
        if (grantPage > 1) {
            assertThat(list).contains("href=\"" + AWAITING_GRANT + "?page=1\">Previous page</a>");
        }

        var approved = page(destination);
        assertThat(approved).contains("<dd>Approved</dd>", "Open environment in Sotto",
                "id=\"direct-request-link\" href=\"" + history + "\"");
        assertThat(link(approved, "Back to awaiting grant")).isEqualTo(source);
        var fulfilled = page(destination);
        assertThat(fulfilled).contains("<dd>Fulfilled</dd>");
        assertThat(link(fulfilled, "Back to awaiting grant")).isEqualTo(source);
    }

    @Test
    void anEmptyAwaitingGrantPageLinksBackToItsFirstPage() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.awaitingGrant(reviewer, ORG, 3)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        assertThat(page(AWAITING_GRANT + "?page=3"))
                .contains("No approved requests awaiting a grant on this page.",
                        "href=\"" + AWAITING_GRANT + "\">Go to first page</a>",
                        "href=\"" + AWAITING_GRANT + "?page=2\">Previous page</a>")
                .doesNotContain("request-time-zone", "request-history-time.js");
    }

    @Test
    void anEmptyLaterQueuePageLinksDirectlyBackToTheFirstPage() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.queue(reviewer, ORG, 6)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        assertThat(page(QUEUE + "?page=6"))
                .contains("No pending requests to review on this page.",
                        "href=\"" + QUEUE + "\">Go to first page</a>",
                        "href=\"" + QUEUE + "?page=5\">Previous page</a>")
                .doesNotContain("request-time-zone", "request-history-time.js");
    }

    @ParameterizedTest
    @CsvSource(value = {
            "/orgs/test-org/reviews|No pending requests to review on this page.",
            "/orgs/test-org/reviews/awaiting-grant|No approved requests awaiting a grant on this page."
    }, delimiter = '|')
    void anEmptySecondQueuePageLinksDirectlyBackToTheFirstPage(String path, String emptyMessage) throws Exception {
        var reviewer = signIn("reviewer");
        var empty = new AccessRequests.QueuePage(List.of(), false, true);
        when(requests.queue(reviewer, ORG, 2)).thenReturn(empty);
        when(requests.awaitingGrant(reviewer, ORG, 2)).thenReturn(empty);

        assertThat(page(path + "?page=2"))
                .contains(emptyMessage,
                        "href=\"" + path + "\">Go to first page</a>",
                        "href=\"" + path + "?page=1\">Previous page</a>");
    }

    @Test
    void anEmptyFirstQueuePageNeedsNoAdditionalLink() throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.queue(reviewer, ORG, 1)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        assertThat(page(QUEUE)).doesNotContain("Go to first page");
    }

    @ParameterizedTest
    @CsvSource({
            "/orgs/test-org/reviews, 2, true",
            "/orgs/test-org/reviews, 2, false",
            "/orgs/test-org/reviews/awaiting-grant, 2, true",
            "/orgs/test-org/reviews/awaiting-grant, 2, false",
            "/orgs/test-org/reviews, 1, true"
    })
    void queueNavigationNamesTheCurrentPageWhenThereIsMoreThanOnePage(String path, int queuePage, boolean hasNext) throws Exception {
        var reviewer = signIn("reviewer");
        var entries = List.of(new AccessRequests.QueueEntry(id, "Staging", "member-alex", Instant.EPOCH, Instant.EPOCH));
        var pageOfRequests = new AccessRequests.QueuePage(entries, hasNext, true);
        when(requests.queue(reviewer, ORG, queuePage)).thenReturn(pageOfRequests);
        when(requests.awaitingGrant(reviewer, ORG, queuePage)).thenReturn(pageOfRequests);

        var navigation = Pattern.compile("<nav aria-label=\"Review queue pages\">(.*?)</nav>", Pattern.DOTALL)
                .matcher(page(path + (queuePage > 1 ? "?page=" + queuePage : "")));
        assertThat(navigation.find()).as("page navigation").isTrue();
        assertThat(navigation.group(1)).contains("<span>Page " + queuePage + "</span>");
        assertThat(navigation.group(1).contains("Previous page")).isEqualTo(queuePage > 1);
        assertThat(navigation.group(1).contains("Next page")).isEqualTo(hasNext);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/orgs/test-org/reviews", "/orgs/test-org/reviews/awaiting-grant"})
    void aQueueThatFitsOnOnePageKeepsItsCompactLayout(String path) throws Exception {
        var reviewer = signIn("reviewer");
        var entries = List.of(new AccessRequests.QueueEntry(id, "Staging", "member-alex", Instant.EPOCH, Instant.EPOCH));
        var onlyPage = new AccessRequests.QueuePage(entries, false, true);
        when(requests.queue(reviewer, ORG, 1)).thenReturn(onlyPage);
        when(requests.awaitingGrant(reviewer, ORG, 1)).thenReturn(onlyPage);

        assertThat(page(path)).doesNotContain("Review queue pages", "Page 1");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 6})
    void reviewQueueLinksIdentifyTheRequesterWhenEnvironmentLabelsMatch(int queuePage) throws Exception {
        var reviewer = signIn("reviewer");
        var otherId = UUID.randomUUID();
        var entries = List.of(
                new AccessRequests.QueueEntry(id, "Staging", "member-alex", Instant.EPOCH, null),
                new AccessRequests.QueueEntry(otherId, "Staging", "member-sam", Instant.EPOCH, null));
        when(requests.queue(reviewer, ORG, queuePage)).thenReturn(new AccessRequests.QueuePage(entries, false, true));
        var pageQuery = queuePage > 1 ? "?page=" + queuePage : "";

        assertThat(page(QUEUE + pageQuery))
                .containsPattern("<a href=\"" + Pattern.quote(history + pageQuery)
                        + "\"\\s+aria-label=\"Staging, requested by member-alex\">Staging</a>")
                .containsPattern("<a href=\"" + Pattern.quote("/requests/" + otherId + pageQuery)
                        + "\"\\s+aria-label=\"Staging, requested by member-sam\">Staging</a>")
                .doesNotContain("Go to first page");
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
    void reviewerCanTellRequestsForEnvironmentsWithTheSameLabelApart() throws Exception {
        var reviewer = signIn("reviewer");
        var liveRequest = UUID.randomUUID();
        var testRequest = UUID.randomUUID();
        when(requests.detail(reviewer, liveRequest)).thenReturn(detail("Payments", "Pending", false, "payments-live"));
        when(requests.detail(reviewer, testRequest)).thenReturn(detail("Payments", "Pending", false, "payments-test"));

        var cases = List.of(
                new String[] {liveRequest.toString(), "payments-live", "payments-test"},
                new String[] {testRequest.toString(), "payments-test", "payments-live"});
        for (var c : cases) {
            var html = page("/requests/" + c[0]);
            assertThat(html).contains("<h1>Payments</h1>")
                    .containsSubsequence("<dt>Sotto environment ID</dt>", ">" + c[1] + "</dd>",
                            "action=\"/requests/" + c[0] + "/actions\"", "Approve request")
                    .doesNotContain(">" + c[2] + "</dd>");
        }
    }

    @Test
    void requestReasonExposesOnlyCurrentValidationFeedback() throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/env";
        var reason = "a".repeat(501);
        var error = "Use up to 500 characters of plain text for the reason.";
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, "env", reason, null, 0L)).thenReturn(requestableEnvironment(error));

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
    void memberCanDistinguishAndOpenEnvironmentsWithTheSameLabel() throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var entries = List.of(new EnvironmentCatalogue.Environment("payments-live", "Payments"),
                new EnvironmentCatalogue.Environment("payments-test", "Payments"));
        var firstPage = new EnvironmentCatalogue.Page(entries, false, false, false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(1, firstPage)));

        var listed = page(catalogue);
        for (var entry : entries) {
            when(requests.inspect(member, ORG, entry.id())).thenReturn(requestableEnvironment(null));
            var destination = link(listed, "Payments (" + entry.id() + ")");
            assertThat(destination).isEqualTo(catalogue + "/" + entry.id());
            assertThat(page(destination)).contains("<h1>Payments</h1>");
            verify(requests).inspect(member, ORG, entry.id());
        }
    }

    @Test
    void memberCanFollowAnEnvironmentLinkAndReturnToTheSameCataloguePage() throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var firstPage = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), false, false, false, true, false);
        var secondPage = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("env", "Payments")), false, false, false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(1, firstPage, 2, secondPage)));
        when(requests.inspect(member, ORG, "env")).thenReturn(requestableEnvironment(null));

        var listed = page(catalogue + "?page=2");
        assertThat(listed).contains("<span>Page 2</span>");
        var environment = page(link(listed, "Payments (env)"));
        assertThat(environment).contains("<h1>Payments</h1>");
        assertThat(page(link(environment, "Requestable environments")))
                .contains("<span>Page 2</span>", ">Payments (env)</a>").doesNotContain(">Staging (staging)</a>");
        assertThat(page(link(page(catalogue + "/env"), "Requestable environments")))
                .contains("<span>Page 1</span>", ">Staging (staging)</a>");
    }

    @Test
    void openingAResultKeepsItsCatalogueSearch() throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var filtered = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("env", "Payments")), false, false, false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(2, filtered), "Payments + staging"));

        when(requests.inspect(member, ORG, "env")).thenReturn(requestableEnvironment(null));
        var query = "?page=2&q=Payments%20%2B%20staging";
        var results = page(catalogue + query);

        var destination = link(results, "Payments (env)");
        assertThat(destination).isEqualTo(catalogue + "/env" + query);
        var returned = page(link(page(destination), "Requestable environments"));
        assertThat(returned).contains("value=\"Payments + staging\"", "<span>Page 2</span>", ">Payments (env)</a>");
    }

    @ParameterizedTest
    @CsvSource({"1, false", "2, false", "1, true", "2, true"})
    void submitReopenAndWithdrawKeepTheCatalogueLocation(int cataloguePage, boolean filtered) throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var environment = catalogue + "/env";
        var query = cataloguePage > 1 ? "?page=" + cataloguePage : "";
        if (filtered) query += (cataloguePage > 1 ? "&" : "?") + "q=Payments%20%2B%20staging%20%26%20QA";
        var requestPath = history + query;
        var pending = new AccessRequests.Page("Payments", new AccessRequests.Open(id, "Pending"), false, true,
                ENVIRONMENT, MEMBERS, null, true);
        when(requests.inspect(member, ORG, "env")).thenReturn(requestableEnvironment(null), pending);
        when(requests.submit(member, ORG, "env", "handover", null, 0L)).thenReturn(pending);
        when(requests.detail(member, id)).thenReturn(
                detail("Payments", "Pending", true), detail("Payments", "Withdrawn", true));
        when(requests.act(member, id, AccessRequests.Action.WITHDRAW, null)).thenReturn(true);

        var intake = page(environment + query);
        assertThat(link(intake, "Requestable environments")).isEqualTo(catalogue + query);
        var submit = formAction(intake);
        assertThat(submit).isEqualTo(environment + "/requests" + query);
        mvc.perform(post(URI.create(submit)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "handover"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));
        assertThat(link(page(environment + query), "View your request")).isEqualTo(requestPath);

        var open = page(requestPath);
        assertThat(link(open, "Requestable environments")).isEqualTo(catalogue + query);
        assertThat(open).contains("id=\"direct-request-link\" href=\"" + history + "\"");
        var withdraw = formAction(open);
        assertThat(withdraw).isEqualTo(history + "/actions" + query);
        mvc.perform(post(URI.create(withdraw)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "withdraw"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));
        var withdrawn = page(requestPath);
        assertThat(withdrawn).contains("<dd>Withdrawn</dd>");
        assertThat(link(withdrawn, "Requestable environments")).isEqualTo(catalogue + query);
        assertThat(link(withdrawn, "Open published environment")).isEqualTo(environment + query);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void ownerCanReturnToTheCataloguePageAfterPublishing(int cataloguePage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var pageQuery = cataloguePage > 1 ? "?page=" + cataloguePage : "";
        var origin = new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(1, origin, 2, origin)));
        when(requests.inspect(owner, ORG, "env")).thenReturn(requestableEnvironment(null));
        assertThat(page(catalogue + pageQuery)).contains("name=\"page\" value=\"" + cataloguePage + "\"");

        var redirect = mvc.perform(post(catalogue).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "env").param("label", "Payments")
                        .param("page", Integer.toString(cataloguePage)))
                .andExpect(status().isSeeOther()).andReturn().getResponse();
        var environment = page(redirect.getRedirectedUrl());
        var returnLink = link(environment, "Requestable environments");

        assertThat(returnLink).isEqualTo(catalogue + pageQuery);
        var returned = page(returnLink);
        if (cataloguePage > 1) {
            assertThat(returned).contains("<span>Page " + cataloguePage + "</span>");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?page=2", "?page=2&q=Payments%20%2B%20staging"})
    void aMissingEnvironmentLinksBackToTheCatalogue(String pageQuery) throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        when(requests.inspect(member, ORG, "env")).thenThrow(new AccessRequests.Missing());

        var error = mvc.perform(get(URI.create(catalogue + "/env" + pageQuery)))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();

        assertThat(error).contains("This page is unavailable.", "Sotto Access home")
                .doesNotContain("Retry this page", "Request access for myself");
        assertThat(link(error, "Return to catalogue")).isEqualTo(catalogue + pageQuery);
    }

    @Test
    void aRequestForAnUnpublishedEnvironmentReturnsToTheCataloguePage() throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var cataloguePage = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), false, false, false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(2, cataloguePage)));
        var reason = "Check the staging deployment";
        when(requests.submit(member, ORG, "env", reason, null, 0L)).thenThrow(new AccessRequests.Missing());

        var error = mvc.perform(post(catalogue + "/env/requests?page=2")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("reason", reason))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();

        assertThat(error).contains("This page is unavailable.")
                .doesNotContain("Retry this page", "Request access for myself", reason);
        assertThat(page(link(error, "Return to catalogue")))
                .contains("<span>Page 2</span>", ">Staging (staging)</a>");
    }

    @ParameterizedTest
    @CsvSource({"'', false", "'?page=2', false", "'?page=2', true", "'?page=2&q=Payments%20%2B%20staging', true"})
    void anUnavailableSubmissionLinksBackToTheEnvironment(String pageQuery, boolean databaseOutage) throws Exception {
        var requester = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var environment = catalogue + "/env";
        var reason = "Check the staging deployment";
        when(requests.submit(requester, ORG, "env", reason, null, 0L)).thenThrow(outage(databaseOutage));
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));

        var error = mvc.perform(post(URI.create(environment + "/requests" + pageQuery))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("reason", reason))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertThat(error).contains(unavailableMessage(databaseOutage), "Sotto Access home")
                .doesNotContain("Retry this page", "Request access for myself", reason);

        var recovery = link(error, "Return to environment");
        assertThat(recovery).isEqualTo(environment + pageQuery);
        var recovered = page(recovery);
        assertThat(recovered).contains("Request access for myself");
        assertThat(link(recovered, "Requestable environments")).isEqualTo(catalogue + pageQuery);
        verify(requests).submit(requester, ORG, "env", reason, null, 0L);
        verify(requests).inspect(requester, ORG, "env");
    }

    @ParameterizedTest
    @ValueSource(strings = {"payments-test", "payments-live"})
    void requestFormIdentifiesTheEnvironmentEvenAfterRejection(String environment) throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/" + environment;
        var reason = "a".repeat(501);
        when(requests.inspect(requester, ORG, environment)).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, environment, reason, null, 0L))
                .thenReturn(requestableEnvironment("Use up to 500 characters of plain text for the reason."));

        var intake = page(path);
        var rejected = mvc.perform(post(path + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", reason))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        for (var rendered : List.of(intake, rejected)) {
            assertThat(rendered).contains("<h1>Payments</h1>", "Environment ID: <code>" + environment + "</code>");
            assertThat(formAction(rendered)).isEqualTo(path + "/requests");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?page=2", "?page=2&q=Payments%20%2B%20staging"})
    void publishedEnvironmentOffersItsCanonicalLinkEvenAfterRejectedSubmission(String pageQuery) throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/env";
        var reason = "a".repeat(501);
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, "env", reason, null, 0L))
                .thenReturn(requestableEnvironment("Use up to 500 characters of plain text for the reason."));

        var action = path + "/requests" + pageQuery;
        var intake = page(path + pageQuery);
        assertThat(formAction(intake)).isEqualTo(action);
        var rejected = mvc.perform(post(URI.create(action)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", reason))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        var manualCopy = "Open the link and copy its address from the browser address bar.";
        for (var rendered : List.of(intake, rejected)) {
            assertThat(rendered).contains(
                    "src=\"/js/request-link.js\"",
                    "id=\"copy-environment\" type=\"button\" hidden",
                    "data-copy-path=\"" + path + "\"",
                    "Copy environment link</button>",
                    "<span id=\"copy-result\" role=\"status\"></span>",
                    "href=\"" + path + "\">published environment</a>",
                    "href=\"/orgs/" + ORG + "/environments" + pageQuery.replace("&", "&amp;") + "\">Requestable environments</a>",
                    "<noscript>" + manualCopy + "</noscript>")
                    .containsOnlyOnce(manualCopy);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pending", "Approved", "Declined", "Withdrawn", "Fulfilled", "Access already granted", "Closed"})
    void requesterCanReturnToTheCatalogueFromSavedHistory(String state) throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenReturn(detail("Payments", state, true));

        var rendered = page(history);
        assertThat(rendered).contains("<dd>" + state + "</dd>").doesNotContain(REVIEW_NEXT_LABEL);
        assertThat(link(rendered, "Requestable environments")).isEqualTo("/orgs/" + ORG + "/environments");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Withdrawn", "Declined"})
    void declinedOrWithdrawnHistoryReopensTheRenamedEnvironmentWithoutSubmittingARequest(String state) throws Exception {
        var requester = signIn("requester");
        var environmentPath = "/orgs/" + ORG + "/environments/env";
        var query = "?page=2&q=Payments%20%2B%20staging";
        var oldHistoryPath = history + query;
        var newId = UUID.randomUUID();
        when(requests.detail(requester, id)).thenReturn(detail("Payments demo", state, true));
        when(requests.inspect(requester, ORG, "env")).thenReturn(
                new AccessRequests.Page("Ledger sandbox", null, false, true, ENVIRONMENT, MEMBERS, null, true));

        var originalHistory = page(oldHistoryPath);
        assertThat(originalHistory).contains("<h1>Payments demo</h1>", "<dd>" + state + "</dd>");
        var reopened = link(originalHistory, "Open published environment");
        assertThat(reopened).isEqualTo(environmentPath + query);
        assertThat(page(reopened)).contains("<h1>Ledger sandbox</h1>", "Request access for myself",
                "action=\"" + environmentPath + "/requests" + query.replace("&", "&amp;") + "\"");
        assertThat(page(oldHistoryPath)).isEqualTo(originalHistory);
        verify(requests, times(2)).detail(requester, id);
        verify(requests).inspect(requester, ORG, "env");
        verifyNoMoreInteractions(requests);

        when(requests.submit(requester, ORG, "env", "new handover", null, 0L)).thenReturn(new AccessRequests.Page(
                "Ledger sandbox", new AccessRequests.Open(newId, "Pending"), false, true, ENVIRONMENT, MEMBERS, null, true));
        mvc.perform(post(URI.create(environmentPath + "/requests" + query)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "new handover"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", "/requests/" + newId + query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Withdrawn", "Declined"})
    void reopeningFromSavedHistoryShowsTheExistingRequestOrUnavailablePage(String state) throws Exception {
        var requester = signIn("requester");
        var newer = UUID.randomUUID();
        when(requests.detail(requester, id)).thenReturn(detail("Payments demo", state, true));
        when(requests.inspect(requester, ORG, "env")).thenReturn(new AccessRequests.Page(
                "Ledger sandbox", new AccessRequests.Open(newer, "Pending"), false, true, ENVIRONMENT, MEMBERS, null, true))
                .thenThrow(new AccessRequests.Missing());

        var reopened = link(page(history), "Open published environment");
        assertThat(link(page(reopened), "View your request")).isEqualTo("/requests/" + newer);
        var unavailable = mvc.perform(get(reopened)).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertThat(unavailable).contains("This page is unavailable.");
    }

    @Test
    void requestHistoryRendersUtcAndHidesTheLocalTimeControlUntilJavaScriptRuns() throws Exception {
        var requester = signIn("requester");
        var submitted = Instant.parse("2026-12-09T00:15:00.123456Z");
        var approved = Instant.parse("2026-12-09T00:45:00Z");
        var events = List.of(new AccessRequests.Event("Pending", "requester", submitted, null, null),
                new AccessRequests.Event("Approved", "reviewer", approved, null, null));
        when(requests.detail(requester, id)).thenReturn(new AccessRequests.Detail(
                new AccessRequests.Request("Payments", "requester", null, "Approved"), events, true, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env"));

        assertThat(page(history)).contains("datetime=\"" + submitted + "\"", "9 Dec 2026, 00:15 UTC",
                "datetime=\"" + approved + "\"", "9 Dec 2026, 00:45 UTC",
                "src=\"/js/request-history-time.js\"", "<label id=\"request-time-zone\" class=\"screen-only\" hidden>",
                "<input type=\"checkbox\" autocomplete=\"off\"> Show local time");
    }

    @Test
    void requesterIdWrapsInsteadOfWideningTheHistory() throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenReturn(detail("Payments", "Pending", true));

        assertThat(page(history)).contains("<dt>Requested by</dt><dd class=\"requester\">requester</dd>");
        assertThat(new ClassPathResource("static/css/access.css").getContentAsString(StandardCharsets.UTF_8))
                .containsPattern("\\.requester\\b[^{]*\\{\\s*overflow-wrap: anywhere;");
    }

    @Test
    void requesterDoesNotSeeTheReviewQueueLink() throws Exception {
        var requester = signIn("requester");
        when(requests.detail(requester, id)).thenReturn(detail("Payments", "Pending", true));
        when(requests.queue(requester, ORG, 1)).thenThrow(new AccessDeniedException("reviewer required"));

        assertThat(page(history)).doesNotContain("Review queue", QUEUE);
        mvc.perform(get(QUEUE)).andExpect(status().isForbidden());
        mvc.perform(get(NEXT_REVIEW)).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @CsvSource({"reviewer, false, 2", "requester, true, 1"})
    void printedHistoryLeavesOutEveryFormAndPageControl(String user, boolean mine, int forms) throws Exception {
        var identity = signIn(user);
        when(requests.detail(identity, id)).thenReturn(detail("Payments", "Pending", mine));

        var controls = Pattern.compile("<(?:form|label id=\"request-time-zone\"|button id=\"copy-request\"|span id=\"copy-result\")[^>]*>")
                .matcher(page(history)).results().map(MatchResult::group).toList();
        assertThat(controls).hasSize(forms + 3).allSatisfy(tag -> assertThat(tag).containsPattern("class=\"[^\"]*\\bscreen-only\\b"));
    }

    private static RuntimeException outage(boolean databaseOutage) {
        return databaseOutage ? new CannotGetJdbcConnectionException("fixture database connection failure")
                : new MetadataUnavailable();
    }

    private static String unavailableMessage(boolean databaseOutage) {
        return databaseOutage ? "Sotto Access is temporarily unavailable." : "Sotto is temporarily unavailable.";
    }

    @Test
    void temporaryRequestNormalisesAnExplicitOffsetAndRejectsAnUnzonedTime() throws Exception {
        var requester = signIn("requester");
        var environmentPath = "/orgs/" + ORG + "/environments/env";
        var available = new AccessRequests.Page("Payments", null, false, true, ENVIRONMENT, MEMBERS, null, true, true);
        when(requests.inspect(requester, ORG, "env")).thenReturn(available);
        var end = Instant.parse("2027-01-15T17:00:00Z");
        when(requests.submit(requester, ORG, "env", "Handover", end, 0L)).thenReturn(
                new AccessRequests.Page("Payments", new AccessRequests.Open(id, "Pending"), false, true,
                        ENVIRONMENT, MEMBERS, null, true, true));

        assertThat(page(environmentPath)).contains("name=\"requestedEnd\"", "with a UTC offset");
        var invalid = mvc.perform(post(environmentPath + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "Handover").param("requestedEnd", "2027-01-15T18:00"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(invalid).contains("request-end-error requested-end-help", "aria-invalid=\"true\"",
                "Handover", "2027-01-15T18:00");
        verify(requests, never()).submit(requester, ORG, "env", "Handover", null, 0L);

        mvc.perform(post(environmentPath + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "Handover").param("requestedEnd", "2027-01-15T18:00:00+01:00"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", history));
        verify(requests, times(1)).submit(requester, ORG, "env", "Handover", end, 0L);
    }

    @Test
    void retryKeepsTheRequestedEndWhenTemporaryAccessBecomesUnavailable() throws Exception {
        var requester = signIn("requester");
        var environmentPath = "/orgs/" + ORG + "/environments/env";
        var end = Instant.parse("2027-01-15T17:00:00Z");
        var problem = "Temporary requests are currently unavailable for this environment.";
        when(requests.submit(requester, ORG, "env", "Handover", end, 0L)).thenReturn(
                new AccessRequests.Page("Payments", null, false, true, ENVIRONMENT, MEMBERS, problem, true, false));

        var rejected = mvc.perform(post(environmentPath + "/requests").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "Handover").param("requestedEnd", end.toString()))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(rejected).contains(problem, "Handover",
                "Clear the end time only if you want to request permanent access.");
        var input = Pattern.compile("name=\"requestedEnd\"[^>]*value=\"([^\"]+)\"").matcher(rejected);
        assertThat(input.find()).isTrue();
        assertThat(input.group(1)).isEqualTo(end.toString());

        mvc.perform(post(formAction(rejected)).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "Handover").param("requestedEnd", input.group(1)))
                .andExpect(status().isBadRequest());
        verify(requests, times(2)).submit(requester, ORG, "env", "Handover", end, 0L);
        verify(requests, never()).submit(requester, ORG, "env", "Handover", null, 0L);
    }

    @Test
    void temporaryApprovalPreservesTheEndOnValidationFailureAndUsesTheStaleDecisionNotice() throws Exception {
        var reviewer = signIn("reviewer");
        var requested = Instant.parse("2027-01-15T17:00:00Z");
        var earlier = Instant.parse("2027-01-15T16:00:00Z");
        when(requests.detail(reviewer, id)).thenReturn(temporaryDetail("Pending", requested, null, null, null));
        when(requests.act(reviewer, id, AccessRequests.Action.APPROVE, null, earlier))
                .thenThrow(new AccessRequests.InvalidTemporaryEnd("Choose a future end time."))
                .thenReturn(false);

        assertThat(page(history)).contains("name=\"approvedEnd\"", "value=\"" + requested + "\"");
        var invalid = mvc.perform(post(history + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "approve").param("approvedEnd", earlier.toString()).param("page", "2"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(invalid).contains("Choose a future end time.", "approval-end-error approved-end-help",
                "value=\"" + earlier + "\"", "aria-invalid=\"true\"", QUEUE + "?page=2");

        mvc.perform(post(history + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "approve").param("approvedEnd", earlier.toString()))
                .andExpect(status().isSeeOther()).andExpect(flash().attribute("requestActionNotice", STALE_REVIEW_NOTICE));
    }

    @Test
    void temporaryHistoryShowsBothDurationsAndDoesNotEquateOverdueWithRemoval() throws Exception {
        var reviewer = signIn("reviewer");
        var requested = Instant.parse("2027-01-15T17:00:00Z");
        var approved = Instant.parse("2027-01-15T16:00:00Z");
        var recorded = Instant.parse("2027-01-15T16:30:00.123456Z");
        when(requests.detail(reviewer, id)).thenReturn(temporaryDetail("Fulfilled", requested, approved, "overdue", recorded));

        assertThat(page(history)).contains("Requested end", "Approved end", "Recorded grant deadline",
                "3h from submission", "1h from approval", "overdue for removal. Access may still be active.",
                exactTime(requested), exactTime(approved), exactTime(recorded));
    }

    private static String exactTime(Instant instant) {
        return "<time data-exact-time datetime=\"" + instant + "\">" + instant + "</time>";
    }

    private static AccessRequests.Detail temporaryDetail(String state, Instant requested, Instant approved,
            String status, Instant recorded) {
        var events = approved == null
                ? List.of(new AccessRequests.Event("Pending", "requester", Instant.parse("2027-01-15T14:00:00Z"), null, null))
                : List.of(new AccessRequests.Event("Pending", "requester", Instant.parse("2027-01-15T14:00:00Z"), null, null),
                        new AccessRequests.Event("Approved", "reviewer", Instant.parse("2027-01-15T15:00:00Z"), null, null));
        return new AccessRequests.Detail(new AccessRequests.Request("Payments", "requester", null, state),
                events, false, false, ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env",
                new AccessRequests.Temporary(requested, approved, status, recorded), true);
    }

    @Test
    void renewalIntakeShowsGrantTermsAndSubmitsWithoutAnOriginalRequest() throws Exception {
        var renewals = mock(RenewalRequests.class);
        mvc = views(new RenewalController(renewals));
        var requester = signIn("requester");
        var intake = "/orgs/" + ORG + "/environments/env/renewals";
        var current = Instant.parse("2027-01-15T16:30:00.123456Z");
        var end = Instant.parse("2027-01-16T17:00:00Z");
        when(renewals.inspect(requester, ORG, "env"))
                .thenReturn(new RenewalRequests.Intake("Payments", 19L, 2L, current, null, true));
        when(renewals.submit(requester, ORG, "env", end, 19L, 2L, 0L)).thenReturn(id);

        assertThat(page(intake)).contains("Grant generation", ">19</dd>", "Deadline revision",
                ">2</dd>", ">" + current + "</time>", "Request renewal",
                "name=\"grantGeneration\" value=\"19\"", "name=\"deadlineRevision\" value=\"2\"");
        var invalid = mvc.perform(post(intake).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("requestedEnd", "2027-01-16T18:00")
                        .param("grantGeneration", "19").param("deadlineRevision", "2"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(invalid).contains("with a UTC offset", "renewal-end-error renewal-end-help",
                "value=\"2027-01-16T18:00\"");
        verify(renewals, never()).submit(requester, ORG, "env", end, 19L, 2L, 0L);

        mvc.perform(post(intake).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("requestedEnd", "2027-01-16T18:00:00+01:00")
                        .param("grantGeneration", "19").param("deadlineRevision", "2"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", "/renewals/" + id));
        verify(renewals).submit(requester, ORG, "env", end, 19L, 2L, 0L);
    }

    @Test
    void renewalIntakeRejectsSubmissionWithoutBothDisplayedTerms() throws Exception {
        var renewals = mock(RenewalRequests.class);
        mvc = views(new RenewalController(renewals));
        signIn("requester");
        var intake = "/orgs/" + ORG + "/environments/env/renewals";

        for (String supplied : List.of("grantGeneration", "deadlineRevision")) {
            mvc.perform(post(intake).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .param("requestedEnd", "2027-01-16T17:00:00Z").param(supplied, "2"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoMoreInteractions(renewals);
    }

    @Test
    void renewalReviewKeepsItsQueuePageAndShowsTheSottoHandoffAfterApproval() throws Exception {
        var renewals = mock(RenewalRequests.class);
        mvc = views(new RenewalController(renewals));
        var reviewer = signIn("reviewer");
        var current = Instant.parse("2027-01-15T16:30:00.123456Z");
        var requested = Instant.parse("2027-01-16T17:00:00Z");
        var approved = Instant.parse("2027-01-16T16:00:00Z");
        var queue = QUEUE + "/renewals";
        var detail = "/renewals/" + id;
        var events = List.of(new RenewalRequests.Event("Pending", "requester", Instant.EPOCH));
        when(renewals.queue(reviewer, ORG, 2)).thenReturn(new RenewalRequests.QueuePage(
                List.of(new RenewalRequests.Entry(id, "Payments", "requester")), false));
        when(renewals.detail(reviewer, id)).thenReturn(
                new RenewalRequests.Detail(ORG, "env", "Payments", "requester", "Pending", 19L, 2L, current,
                        requested, null, null, ENVIRONMENT, false, true, false, events),
                new RenewalRequests.Detail(ORG, "env", "Payments", "requester", "Approved", 19L, 2L, current,
                        requested, approved, null, ENVIRONMENT, false, false, false, events));
        when(renewals.act(reviewer, id, AccessRequests.Action.APPROVE, approved)).thenReturn(true);

        assertThat(page(queue + "?page=2")).contains(detail + "?page=2", "Payments", "requester");
        assertThat(page(detail + "?page=2")).contains(queue + "?page=2", detail + "/actions?page=2",
                ">" + current + "</time>", ">" + requested + "</time>", "Approve renewal", "Decline renewal")
                .doesNotContain("Awaiting extension in Sotto", "Original access request", "Withdraw renewal");
        mvc.perform(post(detail + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "approve").param("approvedEnd", approved.toString()).param("page", "2"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", detail + "?page=2"));
        assertThat(page(detail + "?page=2")).contains("Awaiting extension in Sotto", ">" + approved + "</time>",
                ENVIRONMENT.toString()).doesNotContain("Approve renewal", "Grant observed in Sotto");
    }

    @Test
    void elapsedRenewalApprovalShowsSottoObservationWithoutExtensionInstructions() throws Exception {
        var renewals = mock(RenewalRequests.class);
        mvc = views(new RenewalController(renewals));
        var reviewer = signIn("reviewer");
        var current = Instant.parse("2027-01-15T16:30:00Z");
        var approved = Instant.parse("2027-01-16T16:00:00Z");
        var observed = Instant.parse("2027-01-17T17:00:00.123456Z");
        when(renewals.detail(reviewer, id)).thenReturn(new RenewalRequests.Detail(ORG, "env", "Payments",
                "requester", "Approved", 19L, 2L, current, approved, approved, null, ENVIRONMENT,
                false, false, false, List.of(), "scheduled", 20L, 0L, observed, true, RequestReviewPolicy.DEFAULT));

        assertThat(page("/renewals/" + id)).contains("The approved deadline has passed.", "Grant observed in Sotto",
                "<dt>Observed status</dt><dd>scheduled</dd>",
                "<dt>Observed grant generation</dt><dd>20</dd>",
                "<dt>Observed deadline revision</dt><dd>0</dd>",
                "<time datetime=\"" + observed + "\">" + observed + "</time>")
                .doesNotContain("Awaiting extension in Sotto", "Open environment in Sotto");
    }

    @Test
    void staleRenewalDecisionRedirectsWithAStatusNotice() throws Exception {
        var renewals = mock(RenewalRequests.class);
        mvc = views(new RenewalController(renewals));
        var reviewer = signIn("reviewer");
        var detail = "/renewals/" + id;
        when(renewals.act(reviewer, id, AccessRequests.Action.DECLINE, null)).thenReturn(false);
        mvc.perform(post(detail + "/actions").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("action", "decline"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", detail))
                .andExpect(flash().attribute("renewalNotice", "Access skipped your action because the renewal had already changed."));
        verify(renewals).act(reviewer, id, AccessRequests.Action.DECLINE, null);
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
                List.of(new AccessRequests.Event(state, "requester", Instant.EPOCH, null, null)), mine, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env");
    }

    private static AccessRequests.Detail detail(String label, String state, boolean mine, String environmentId) {
        return new AccessRequests.Detail(new AccessRequests.Request(label, "requester", null, state),
                List.of(new AccessRequests.Event(state, "requester", Instant.EPOCH, null, null)), mine, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, environmentId);
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(URI.create(path))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static String link(String html, String label) {
        var match = Pattern.compile("<a href=\"([^\"]+)\"[^>]*>" + Pattern.quote(label) + "</a>").matcher(html);
        assertThat(match.find()).as("link to %s", label).isTrue();
        return HtmlUtils.htmlUnescape(match.group(1));
    }

    private static String formAction(String html) {
        var match = Pattern.compile("<form[^>]*action=\"([^\"]+)\"").matcher(html);
        assertThat(match.find()).as("form action").isTrue();
        return HtmlUtils.htmlUnescape(match.group(1));
    }
}
