package uk.co.getsotto.access.requests;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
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
import static org.mockito.Mockito.verify;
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
        when(requests.act(reviewer, id, decision)).thenReturn(true);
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
        verify(requests).act(reviewer, id, decision);

        var decided = page(redirect.getHeader("Location"));
        assertThat(decided).contains(queueLink).doesNotContain("Approve request", "Decline request", STALE_REVIEW_NOTICE);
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
        var alreadyHandled = new AccessRequests.QueueEntry(UUID.randomUUID(), "Billing", "alex", Instant.EPOCH);
        var next = new AccessRequests.QueueEntry(UUID.randomUUID(), "Reporting", "sam", Instant.EPOCH.plusSeconds(1));
        var later = new AccessRequests.QueueEntry(UUID.randomUUID(), "Releases", "lee", Instant.EPOCH.plusSeconds(2));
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
                : List.of(new AccessRequests.QueueEntry(UUID.randomUUID(), "Reporting", "sam", Instant.EPOCH));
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
    void anApprovalFromAnOldTabExplainsTheRecordedDeclineOnce() throws Exception {
        var reviewer = signIn("reviewer");
        var session = new MockHttpSession();
        var requestPath = history + "?page=2";
        var actionPath = history + "/actions?page=2";
        var pending = detail("Payments", "Pending", false);
        var declined = detail("Payments", "Declined", false);
        when(requests.detail(reviewer, id)).thenReturn(pending, pending, declined);
        when(requests.act(reviewer, id, AccessRequests.Action.DECLINE)).thenReturn(true);
        when(requests.act(reviewer, id, AccessRequests.Action.APPROVE)).thenReturn(false);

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
        when(requests.act(requester, id, AccessRequests.Action.WITHDRAW)).thenReturn(applied);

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

        assertThat(html).contains("<title>Review queue · Sotto Access</title>", "<h1>Review queue</h1>",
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
        doThrow(outage(databaseOutage)).when(requests).act(actor, id, decision);

        var html = mvc.perform(post(history + "/actions" + pageQuery).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", action))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Request history · Sotto Access</title>", "<h1>Request history</h1>",
                "href=\"" + history + pageQuery + "\">Return to request</a>", "Sotto Access home", unavailableMessage(databaseOutage))
                .doesNotContain("Retry this page");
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
    @CsvSource({"1, false", "2, false", "2, true"})
    void unavailableUnpublicationLetsTheOwnerReopenThePreview(int cataloguePage, boolean databaseOutage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish";
        var query = "?page=" + cataloguePage;
        doThrow(outage(databaseOutage)).when(unpublication).confirm(owner, ORG, "env", 7L);
        when(unpublication.preview(owner, ORG, "env")).thenReturn(new EnvironmentUnpublication.Preview("Payments", 8, 3, 1));

        var html = mvc.perform(post(preview + query).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains(unavailableMessage(databaseOutage), "Sotto Access home")
                .doesNotContain("Retry this page", "Confirm unpublication");

        var recovery = link(html, "Return to unpublication preview");
        assertThat(recovery).isEqualTo(preview + query);
        assertThat(page(recovery)).contains("name=\"version\" value=\"8\"",
                "<dt>Pending requests</dt><dd>3</dd>", "href=\"" + catalogue + query + "\">Cancel</a>");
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
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(cataloguePage, remaining)));
        when(unpublication.preview(owner, ORG, "env")).thenThrow(new AccessRequests.Missing());

        var html = mvc.perform(get(preview)).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        var recovery = link(html, "Return to catalogue");
        assertThat(recovery).isEqualTo(catalogue + (cataloguePage > 1 ? "?page=" + cataloguePage : ""));
        assertThat(html).contains("<h1>Unpublish environment</h1>", "This page is unavailable.")
                .doesNotContain("Confirm unpublication");
        assertThat(page(recovery)).contains(">Staging</a>");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aStaleUnpublicationConfirmationLinksBackToTheCatalogue(int cataloguePage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var preview = catalogue + "/env/unpublish?page=" + cataloguePage;
        var publishedAgain = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("env", "Payments")), true, false, true);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(owner, ORG, Map.of(cataloguePage, publishedAgain)));
        when(unpublication.preview(owner, ORG, "env")).thenReturn(
                new EnvironmentUnpublication.Preview("Payments", 7, 0, 0),
                new EnvironmentUnpublication.Preview("Payments", 8, 1, 0));
        doThrow(new AccessRequests.Missing()).when(unpublication).confirm(owner, ORG, "env", 7L);
        assertThat(page(preview)).contains("name=\"version\" value=\"7\"");

        var html = mvc.perform(post(preview).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7"))
                .andExpect(status().isNotFound()).andExpect(flash().attributeCount(0))
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("This page is unavailable.", "Sotto Access home")
                .doesNotContain("Retry this page", "Confirm unpublication", "Payments");

        var recovery = link(html, "Return to catalogue");
        assertThat(recovery).isEqualTo(catalogue + (cataloguePage > 1 ? "?page=" + cataloguePage : ""));
        assertThat(page(recovery)).contains("href=\"" + preview + "\"");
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
    @ValueSource(strings = {QUEUE, AWAITING_GRANT})
    void populatedReviewQueuesRenderUtcWithAnOptionalLocalTimeControl(String path) throws Exception {
        var reviewer = signIn("reviewer");
        var submitted = Instant.parse("2026-12-09T00:15:00.123456Z");
        var entry = new AccessRequests.QueueEntry(id, "Payments", "member-alex", submitted);
        var queuePage = new AccessRequests.QueuePage(List.of(entry), false, true);
        when(requests.queue(reviewer, ORG, 1)).thenReturn(queuePage);
        when(requests.awaitingGrant(reviewer, ORG, 1)).thenReturn(queuePage);

        assertThat(page(path)).contains(
                "<time datetime=\"" + submitted + "\">9 Dec 2026, 00:15 UTC</time>",
                "src=\"/js/request-history-time.js\"", "<label id=\"request-time-zone\" hidden>",
                "<input type=\"checkbox\" autocomplete=\"off\"> Show local time");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void awaitingGrantHistoryReturnsToThePageItCameFrom(int grantPage) throws Exception {
        var reviewer = signIn("reviewer");
        var entry = new AccessRequests.QueueEntry(id, "Payments", "member-alex", Instant.EPOCH);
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
    @ValueSource(ints = {1, 2})
    void theFirstTwoEmptyQueuePagesNeedNoAdditionalLink(int queuePage) throws Exception {
        var reviewer = signIn("reviewer");
        when(requests.queue(reviewer, ORG, queuePage)).thenReturn(new AccessRequests.QueuePage(List.of(), false, true));

        assertThat(page(QUEUE + "?page=" + queuePage)).doesNotContain("Go to first page");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 6})
    void reviewQueueLinksIdentifyTheRequesterWhenEnvironmentLabelsMatch(int queuePage) throws Exception {
        var reviewer = signIn("reviewer");
        var otherId = UUID.randomUUID();
        var entries = List.of(
                new AccessRequests.QueueEntry(id, "Staging", "member-alex", Instant.EPOCH),
                new AccessRequests.QueueEntry(otherId, "Staging", "member-sam", Instant.EPOCH));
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
    void memberCanFollowAnEnvironmentLinkAndReturnToTheSameCataloguePage() throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var firstPage = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), false, true, false);
        var secondPage = new EnvironmentCatalogue.Page(
                List.of(new EnvironmentCatalogue.Environment("env", "Payments")), false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(1, firstPage, 2, secondPage)));
        when(requests.inspect(member, ORG, "env")).thenReturn(requestableEnvironment(null));

        var listed = page(catalogue + "?page=2");
        assertThat(listed).contains("<span>Page 2</span>");
        var environment = page(link(listed, "Payments"));
        assertThat(environment).contains("<h1>Payments</h1>");
        assertThat(page(link(environment, "Requestable environments")))
                .contains("<span>Page 2</span>", ">Payments</a>").doesNotContain(">Staging</a>");
        assertThat(page(link(page(catalogue + "/env"), "Requestable environments")))
                .contains("<span>Page 1</span>", ">Staging</a>");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void submitReopenAndWithdrawKeepTheCataloguePage(int cataloguePage) throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var environment = catalogue + "/env";
        var query = cataloguePage > 1 ? "?page=" + cataloguePage : "";
        var requestPath = history + query;
        var pending = new AccessRequests.Page("Payments", new AccessRequests.Open(id, "Pending"), false, true,
                ENVIRONMENT, MEMBERS, null, true);
        when(requests.inspect(member, ORG, "env")).thenReturn(requestableEnvironment(null), pending);
        when(requests.submit(member, ORG, "env", "handover")).thenReturn(pending);
        when(requests.detail(member, id)).thenReturn(
                detail("Payments", "Pending", true), detail("Payments", "Withdrawn", true));
        when(requests.act(member, id, AccessRequests.Action.WITHDRAW)).thenReturn(true);

        assertThat(page(environment + query)).contains("action=\"" + environment + "/requests" + query + "\"");
        mvc.perform(post(environment + "/requests" + query).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("reason", "handover"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));
        assertThat(link(page(environment + query), "View your request")).isEqualTo(requestPath);

        var open = page(requestPath);
        assertThat(link(open, "Requestable environments")).isEqualTo(catalogue + query);
        assertThat(open).contains("action=\"" + history + "/actions" + query + "\"",
                "id=\"direct-request-link\" href=\"" + history + "\"");
        mvc.perform(post(history + "/actions" + query).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("action", "withdraw"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", requestPath));
        var withdrawn = page(requestPath);
        assertThat(withdrawn).contains("<dd>Withdrawn</dd>");
        assertThat(link(withdrawn, "Requestable environments")).isEqualTo(catalogue + query);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void ownerCanReturnToTheCataloguePageAfterPublishing(int cataloguePage) throws Exception {
        var owner = signIn("owner");
        var catalogue = "/orgs/" + ORG + "/environments";
        var pageQuery = cataloguePage > 1 ? "?page=" + cataloguePage : "";
        var origin = new EnvironmentCatalogue.Page(List.of(), true, false, true);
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
    @ValueSource(strings = {"", "?page=2"})
    void aMissingEnvironmentLinksBackToTheCatalogue(String pageQuery) throws Exception {
        var member = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        when(requests.inspect(member, ORG, "env")).thenThrow(new AccessRequests.Missing());

        var error = mvc.perform(get(catalogue + "/env" + pageQuery))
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
                List.of(new EnvironmentCatalogue.Environment("staging", "Staging")), false, false, false);
        mvc = views(new RequestController(requests, unpublication),
                CatalogueViewFixture.controller(member, ORG, Map.of(2, cataloguePage)));
        var reason = "Check the staging deployment";
        when(requests.submit(member, ORG, "env", reason)).thenThrow(new AccessRequests.Missing());

        var error = mvc.perform(post(catalogue + "/env/requests?page=2")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("reason", reason))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();

        assertThat(error).contains("This page is unavailable.")
                .doesNotContain("Retry this page", "Request access for myself", reason);
        assertThat(page(link(error, "Return to catalogue")))
                .contains("<span>Page 2</span>", ">Staging</a>");
    }

    @ParameterizedTest
    @CsvSource({"'', false", "'?page=2', false", "'?page=2', true"})
    void anUnavailableSubmissionLinksBackToTheEnvironment(String pageQuery, boolean databaseOutage) throws Exception {
        var requester = signIn("requester");
        var catalogue = "/orgs/" + ORG + "/environments";
        var environment = catalogue + "/env";
        var reason = "Check the staging deployment";
        when(requests.submit(requester, ORG, "env", reason)).thenThrow(outage(databaseOutage));
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));

        var error = mvc.perform(post(environment + "/requests" + pageQuery)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED).param("reason", reason))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertThat(error).contains(unavailableMessage(databaseOutage), "Sotto Access home")
                .doesNotContain("Retry this page", "Request access for myself", reason);

        var recovery = link(error, "Return to environment");
        assertThat(recovery).isEqualTo(environment + pageQuery);
        assertThat(page(recovery)).contains("Request access for myself",
                "href=\"" + catalogue + pageQuery + "\">Requestable environments</a>");
        verify(requests).submit(requester, ORG, "env", reason);
        verify(requests).inspect(requester, ORG, "env");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?page=2"})
    void publishedEnvironmentOffersItsCanonicalLinkEvenAfterRejectedSubmission(String pageQuery) throws Exception {
        var requester = signIn("requester");
        var path = "/orgs/" + ORG + "/environments/env";
        var reason = "a".repeat(501);
        when(requests.inspect(requester, ORG, "env")).thenReturn(requestableEnvironment(null));
        when(requests.submit(requester, ORG, "env", reason))
                .thenReturn(requestableEnvironment("Use up to 500 characters of plain text for the reason."));

        var action = path + "/requests" + pageQuery;
        var intake = page(path + pageQuery);
        assertThat(intake).contains("action=\"" + action + "\"");
        var rejected = mvc.perform(post(action).contentType(MediaType.APPLICATION_FORM_URLENCODED)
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
                    "href=\"/orgs/" + ORG + "/environments" + pageQuery + "\">Requestable environments</a>",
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

    @Test
    void requestHistoryRendersUtcAndHidesTheLocalTimeControlUntilJavaScriptRuns() throws Exception {
        var requester = signIn("requester");
        var submitted = Instant.parse("2026-12-09T00:15:00.123456Z");
        var approved = Instant.parse("2026-12-09T00:45:00Z");
        var events = List.of(new AccessRequests.Event("Pending", "requester", submitted, null),
                new AccessRequests.Event("Approved", "reviewer", approved, null));
        when(requests.detail(requester, id)).thenReturn(new AccessRequests.Detail(
                new AccessRequests.Request("Payments", "requester", null, "Approved"), events, true, false,
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env"));

        assertThat(page(history)).contains("datetime=\"" + submitted + "\"", "9 Dec 2026, 00:15 UTC",
                "datetime=\"" + approved + "\"", "9 Dec 2026, 00:45 UTC",
                "src=\"/js/request-history-time.js\"", "<label id=\"request-time-zone\" hidden>",
                "<input type=\"checkbox\" autocomplete=\"off\"> Show local time");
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

    @Test
    void requesterCanReopenPublishedEnvironmentFromWithdrawnRequestAfterLabelChange() throws Exception {
        var requester = signIn("requester");
        var envId = "payments-env";
        var withdrawn = new AccessRequests.Detail(
                new AccessRequests.Request("Payments demo", "requester", null, "Withdrawn"),
                List.of(
                        new AccessRequests.Event("Pending", "requester", Instant.EPOCH, null),
                        new AccessRequests.Event("Withdrawn", "requester", Instant.EPOCH.plusSeconds(60), null)),
                true, false, ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, envId);
        when(requests.detail(requester, id)).thenReturn(withdrawn);
        when(requests.inspect(requester, ORG, envId)).thenReturn(
                new AccessRequests.Page("Ledger sandbox", null, false, true, ENVIRONMENT, MEMBERS, null, true));

        var rendered = page(history);
        assertThat(rendered).contains("<h1>Payments demo</h1>", "<dd>Withdrawn</dd>");
        var environmentPath = link(rendered, "Open published environment");
        assertThat(environmentPath).isEqualTo("/orgs/" + ORG + "/environments/" + envId);

        var environmentPage = page(environmentPath);
        assertThat(environmentPage).contains(
                "<h1>Ledger sandbox</h1>",
                "action=\"/orgs/" + ORG + "/environments/" + envId + "/requests\"",
                "Request access for myself");
        verify(requests, never()).submit(requester, ORG, envId, null);
        verify(requests, never()).submit(requester, ORG, envId, "");
    }

    @ParameterizedTest
    @CsvSource({
            "Pending, true",
            "Approved, true",
            "Declined, true",
            "Fulfilled, true",
            "Withdrawn, false"
    })
    void publishedEnvironmentLinkIsOnlyShownForOwnWithdrawnRequests(String state, boolean mine) throws Exception {
        var actor = signIn(mine ? "requester" : "reviewer");
        when(requests.detail(actor, id)).thenReturn(detail("Payments", state, mine));

        assertThat(page(history)).doesNotContain("Open published environment");
    }

    private static RuntimeException outage(boolean databaseOutage) {
        return databaseOutage ? new CannotGetJdbcConnectionException("fixture database connection failure")
                : new MetadataUnavailable();
    }

    private static String unavailableMessage(boolean databaseOutage) {
        return databaseOutage ? "Sotto Access is temporarily unavailable." : "Sotto is temporarily unavailable.";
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
                ENVIRONMENT, MEMBERS, new Eligibility(true, true, true, true), ORG, "env");
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static String link(String html, String label) {
        var match = Pattern.compile("<a href=\"([^\"]+)\">" + Pattern.quote(label) + "</a>").matcher(html);
        assertThat(match.find()).as("link to %s", label).isTrue();
        return match.group(1);
    }
}
