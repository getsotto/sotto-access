package uk.co.getsotto.access.environments;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CatalogueViewTest {
    private static final String ORG = "test-org";
    private static final String CATALOGUE = "/orgs/" + ORG + "/environments";
    private static final String REVIEWER_GROUPS = "/orgs/" + ORG + "/reviewer-groups";
    private static final String ENVIRONMENT_ERROR = "Enter a Sotto environment ID or a link for this organisation on the connected Sotto instance.";
    private final SottoIdentity owner = new SottoIdentity("https://sotto.test/integrations/access/oidc", "owner");
    private final ConnectionApi.Membership membership = mock(ConnectionApi.Membership.class);
    private final ReviewerGroups reviewerGroups = mock(ReviewerGroups.class);
    private EnvironmentCatalogue catalogue;
    private MockMvc mvc;

    @BeforeEach
    void configureViews() throws Exception {
        var connections = mock(OrganisationConnections.class);
        when(membership.role()).thenReturn(ConnectionApi.Role.OWNER);
        when(connections.requireMember(ORG, owner))
                .thenReturn(new OrganisationConnections.Member(owner.issuer(), ORG, null, membership));
        catalogue = spy(new EnvironmentCatalogue(connections, null, mock(TransactionTemplate.class)));
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true)).when(catalogue).list(owner, ORG, 1, "");
        doThrow(new EnvironmentCatalogue.AlreadyPublished(null)).when(catalogue).publish(owner, ORG, "published", "Payments");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(owner, null, List.of()));

        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        views.setCharacterEncoding(StandardCharsets.UTF_8.name());
        mvc = MockMvcBuilders.standaloneSetup(new CatalogueController(catalogue), new ReviewerGroupController(reviewerGroups))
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
    @ValueSource(booleans = {false, true})
    void showsReviewerGroupNameLimitOnCreateAndEdit(boolean editing) throws Exception {
        var group = new ReviewerGroups.Group(UUID.randomUUID(), "Payments reviewers", 1);
        var selected = editing ? new ReviewerGroups.Detail(group, List.of("alice"), 0, 0, 1) : null;
        when(reviewerGroups.page(owner, ORG, editing ? group.id() : null))
                .thenReturn(new ReviewerGroups.Page(UUID.randomUUID(), List.of(group), selected));

        var request = get(REVIEWER_GROUPS);
        if (editing) {
            request.param("groupId", group.id().toString());
        }
        var html = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains(editing ? "<h2>Edit reviewer group</h2>" : "<h2>Create a reviewer group</h2>",
                "<small id=\"group-name-help\">Use up to 100 characters.</small>");
        assertThat(input(html, "label")).contains("maxlength=\"100\"", "aria-describedby=\"group-name-help\"");
    }

    @Test
    void reviewPolicyPreviewEscapesInstructionsAndKeepsEditTokens() throws Exception {
        var attempt = java.util.UUID.randomUUID();
        var editor = new EnvironmentCatalogue.PolicyEditor(attempt,
                new EnvironmentCatalogue.PublishedLabel("Payments", 4), List.of(), List.of());
        var token = new EnvironmentCatalogue.PolicyToken(attempt, 4, 0);
        String instructions = "<script>alert(1)</script>";
        doReturn(new EnvironmentCatalogue.PolicyResult(editor, instructions, "3", 200, null, false, null, false)).when(catalogue)
                .reviewPolicy(owner, ORG, "payments", token, EnvironmentCatalogue.PolicyAction.PREVIEW, instructions, "3", null);

        var result = mvc.perform(post(CATALOGUE + "/payments/review-policy")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("attempt", attempt.toString()).param("publicationVersion", "4").param("version", "0")
                        .param("action", "preview").param("instructions", instructions).param("reviewerThreshold", "3"))
                .andExpect(status().isOk()).andReturn();
        String html = result.getResponse().getContentAsString();
        assertThat(html).containsPattern(
                "<section>\\s*<h2>Reviewer preview</h2>\\s*<p>Required approvals: <span>3</span></p>\\s*<pre>&lt;script&gt;alert\\(1\\)&lt;/script&gt;</pre>")
                .doesNotContain(instructions);
        assertThat(input(html, "attempt")).contains("value=\"" + attempt + "\"");
        assertThat(input(html, "publicationVersion")).contains("value=\"4\"");
        assertThat(input(html, "version")).contains("value=\"0\"");
        assertThat(input(html, "reviewerThreshold")).contains("min=\"1\"", "max=\"10\"", "value=\"3\"");
    }

    @Test
    void publisherActionsIdentifyEnvironmentsWithTheSameLabel() throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("payments-live", "Payments"),
                new EnvironmentCatalogue.Environment("payments-test", "Payments"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, false, true))
                .when(catalogue).list(owner, ORG, 1, "");

        var html = mvc.perform(get(CATALOGUE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        for (var entry : entries) {
            var path = Pattern.quote(CATALOGUE + "/" + entry.id());
            var name = Pattern.quote("Payments (" + entry.id() + ")");
            assertThat(html)
                    .containsPattern("<a href=\"" + path + "/edit-label\"\\s+aria-label=\"Edit label for "
                            + name + "\">Edit label</a>")
                    .containsPattern("<a href=\"" + path + "/unpublish\"\\s+aria-label=\"Unpublish "
                            + name + "\">Unpublish</a>");
        }
    }

    @Test
    void anUnavailableCatalogueOffersToRetryTheRead() throws Exception {
        doThrow(new MetadataUnavailable()).when(catalogue).list(owner, ORG, 2, "");

        var html = mvc.perform(get(CATALOGUE + "?page=2"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Requestable environments · Sotto Access</title>",
                "<h1>Requestable environments</h1>", "Sotto is temporarily unavailable.",
                "<a href=\"\">Retry this page</a>");
    }

    @Test
    void aDatabaseOutageLetsTheMemberRetryTheCataloguePage() throws Exception {
        var failure = new CannotGetJdbcConnectionException("fixture database connection failure");
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Staging"));
        doThrow(failure).doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, false, true))
                .when(catalogue).list(owner, ORG, 2, "");
        var path = CATALOGUE + "?page=2";

        var unavailable = mvc.perform(get(path)).andExpect(status().isServiceUnavailable())
                .andReturn().getResponse().getContentAsString();
        assertThat(unavailable).contains("<h1>Requestable environments</h1>",
                "Sotto Access is temporarily unavailable.", "<a href=\"\">Retry this page</a>")
                .doesNotContain(failure.getMessage(), "Publish environment");

        var recovered = mvc.perform(get(path)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(recovered).contains("<span>Page 2</span>", ">Staging (staging)</a>").doesNotContain("Retry this page");
    }

    @Test
    void aDatabaseOutageDuringPublicationLinksBackToTheCataloguePage() throws Exception {
        var failure = new CannotGetJdbcConnectionException("fixture database connection failure");
        doThrow(failure).when(catalogue).publish(owner, ORG, "staging", "Staging");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "staging").param("label", "Staging").param("page", "2"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Sotto Access is temporarily unavailable.",
                "href=\"" + CATALOGUE + "?page=2\">Return to catalogue</a>")
                .doesNotContain(failure.getMessage(), "Retry this page", "Publish environment");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void anUnavailablePublicationLinksBackToTheCataloguePage(int page) throws Exception {
        doThrow(new MetadataUnavailable()).when(catalogue).publish(owner, ORG, "staging", "Staging");
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true)).when(catalogue).list(owner, ORG, page, "");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "staging").param("label", "Staging")
                        .param("page", Integer.toString(page)))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Sotto Access home").doesNotContain("Retry this page", "Publish environment");
        var link = Pattern.compile("<a href=\"([^\"]+)\">Return to catalogue</a>").matcher(html);
        assertThat(link.find()).as("return to catalogue link").isTrue();
        var destination = link.group(1);
        assertThat(destination).isEqualTo(CATALOGUE + (page > 1 ? "?page=" + page : ""));

        var returned = mvc.perform(get(destination))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(input(returned, "page")).contains("value=\"" + page + "\"");
    }

    @Test
    void anUnavailableCatalogueAfterARejectedPublicationLinksBackToTheCataloguePage() throws Exception {
        doThrow(new MetadataUnavailable()).when(catalogue).list(owner, ORG, 2, "");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "published").param("label", "Payments").param("page", "2"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("href=\"" + CATALOGUE + "?page=2\">Return to catalogue</a>")
                .doesNotContain("Retry this page");
    }

    @Test
    void offersACatalogueSearchThatStartsOnTheFirstPage() throws Exception {
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, "");

        var html = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        var form = Pattern.compile("<form method=\"get\" action=\"" + CATALOGUE + "\">(.*?)</form>", Pattern.DOTALL)
                .matcher(html);
        assertThat(form.find()).as("catalogue search form").isTrue();
        assertThat(form.group(1)).contains("Search by environment label", "type=\"search\" name=\"q\"")
                .doesNotContain("name=\"page\"");
    }

    @Test
    void searchKeepsTheTermWhenPagingAndCanBeClearedFromEmptyResults() throws Exception {
        String search = "STAGING + &";
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Payments staging + &"));
        doReturn(new EnvironmentCatalogue.Page(entries, false, false, false, true, false)).when(catalogue).list(owner, ORG, 1, search);
        doReturn(new EnvironmentCatalogue.Page(List.of(), false, false, false, false, false)).when(catalogue).list(owner, ORG, 2, search);
        doReturn(new EnvironmentCatalogue.Page(List.of(new EnvironmentCatalogue.Environment("live", "Live")),
                false, false, false, false, false)).when(catalogue).list(owner, ORG, 1, "");

        var first = mvc.perform(get(CATALOGUE).param("q", "  " + search + "  "))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        String encodedSearch = "STAGING%20%2B%20%26";
        var next = CATALOGUE + "?page=2&amp;q=" + encodedSearch;
        assertThat(first).contains(">Payments staging + &amp; (staging)</a>", "value=\"STAGING + &amp;\"",
                "href=\"" + next + "\">Next page</a>");

        var empty = mvc.perform(get(URI.create(next.replace("&amp;", "&"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(empty).contains("No environments match your search on this page.",
                "href=\"" + CATALOGUE + "?page=1&amp;q=" + encodedSearch + "\">Previous page</a>",
                "href=\"" + CATALOGUE + "\">Clear search</a>");

        var cleared = mvc.perform(get(CATALOGUE))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(cleared).contains(">Live (live)</a>").doesNotContain("Clear search");
    }

    @Test
    void rejectedPublicationReturnsToTheFilteredCatalogue() throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Payments staging"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, "staging");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "published").param("label", "Payments").param("page", "2").param("q", "staging"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains(">Payments staging (staging)</a>", "<span>Page 2</span>",
                "href=\"" + CATALOGUE + "?page=1&amp;q=staging\">Previous page</a>");
    }

    @Test
    void singlePageCatalogueSkipsPagination() throws Exception {
        var html = mvc.perform(get(CATALOGUE)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).doesNotContain("aria-label=\"Catalogue pages\"", "<span>Page 1</span>", "Go to first page");
    }

    @Test
    void emptyLaterCataloguePageLinksDirectlyToTheFirstPage() throws Exception {
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true)).when(catalogue).list(owner, ORG, 6, "");

        var html = mvc.perform(get(CATALOGUE).param("page", "6"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).containsSubsequence("No published environments on this page.",
                "href=\"" + CATALOGUE + "\">Go to first page</a>",
                "href=\"" + CATALOGUE + "?page=5\">Previous page</a>", "<span>Page 6</span>");
    }

    @Test
    void emptySecondCataloguePageCanReturnWithPreviousPage() throws Exception {
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, "");

        var html = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("href=\"" + CATALOGUE + "?page=1\">Previous page</a>")
                .doesNotContain("Go to first page");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void showsTheCurrentCataloguePageIncludingOnTheLastPage(boolean hasNext) throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Staging"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, hasNext, true)).when(catalogue).list(owner, ORG, 2, "");
        var html = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).containsSubsequence("<nav aria-label=\"Catalogue pages\">",
                "href=\"" + CATALOGUE + "?page=1\">Previous page</a>", "<span>Page 2</span>", "</nav>");
        assertThat(html).contains("href=\"" + CATALOGUE + "/staging/unpublish?page=2\"");
        if (hasNext) {
            assertThat(html).contains("href=\"" + CATALOGUE + "?page=3\">Next page</a>");
        } else {
            assertThat(html).doesNotContain("Next page");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"published", "invalid id"})
    void rejectedPublicationKeepsTheRenderedCataloguePage(String environment) throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Staging"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, true, true)).when(catalogue).list(owner, ORG, 2, "");
        var formPage = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(input(formPage, "page")).contains("value=\"2\"");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", environment).param("label", "Payments").param("page", "2"))
                .andExpect(status().is(environment.equals("published") ? 409 : 400))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("href=\"" + CATALOGUE + "/staging?page=2\"", ">Staging (staging)</a>",
                "<span>Page 2</span>", "value=\"" + environment + "\"", "value=\"Payments\"");
    }

    @Test
    void aPublicationConflictShowsTheCurrentLabelFromAnotherPage() throws Exception {
        var existing = new EnvironmentCatalogue.Environment("published", "Payments & <staging>");
        var other = new EnvironmentCatalogue.Environment("reporting", "Reporting");
        doReturn(new EnvironmentCatalogue.Page(List.of(existing), true, true, true, true, true)).when(catalogue).list(owner, ORG, 1, "");
        doReturn(new EnvironmentCatalogue.Page(List.of(other), true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, "");
        doThrow(new EnvironmentCatalogue.AlreadyPublished(existing.label()))
                .when(catalogue).publish(owner, ORG, existing.id(), "Payments");

        var firstPage = mvc.perform(get(CATALOGUE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(firstPage).contains(">Payments &amp; &lt;staging&gt; (published)</a>");

        var conflict = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "published").param("label", "Payments").param("page", "2"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(conflict).contains("<span>Page 2</span>", ">Reporting (reporting)</a>",
                "This environment is already published as “Payments &amp; &lt;staging&gt;”.")
                .doesNotContain("Payments & <staging>");
        assertThat(input(conflict, "label")).contains("value=\"Payments\"");

        when(membership.ownsEnvironment(existing.id())).thenReturn(true);
        mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", existing.id()).param("label", existing.label()).param("page", "2"))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", CATALOGUE + "/published?page=2"));
    }

    @Test
    void editFormsForSameLabelShowTheMatchingEnvironmentId() throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("payments-test", "Payments"),
                new EnvironmentCatalogue.Environment("payments-live", "Payments"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, false, true)).when(catalogue).list(owner, ORG, 1, "");
        for (var entry : entries) {
            doReturn(new EnvironmentCatalogue.PublishedLabel(entry.label(), 1))
                    .when(catalogue).labelForEdit(owner, ORG, entry.id());
        }

        for (var entry : entries) {
            var path = CATALOGUE + "/" + entry.id() + "/edit-label";
            var form = mvc.perform(get(path)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(form)
                    .contains("action=\"" + path + "\"")
                    .contains("<span id=\"environment-id\" class=\"environment-id\">" + entry.id() + "</span>");
        }
    }

    @Test
    void editLabelOpensAFormWithTheCurrentLabelVersionAndCatalogueSearch() throws Exception {
        var entry = new EnvironmentCatalogue.Environment("staging", "Payments & <staging>");
        doReturn(new EnvironmentCatalogue.Page(List.of(entry), true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, "staging + QA");
        doReturn(new EnvironmentCatalogue.PublishedLabel(entry.label(), 7))
                .when(catalogue).labelForEdit(owner, ORG, "staging");

        var query = "?page=2&q=staging%20%2B%20QA";
        var path = CATALOGUE + "/staging/edit-label" + query;
        var htmlQuery = query.replace("&", "&amp;");
        var listing = mvc.perform(get(URI.create(CATALOGUE + query))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(listing).contains("href=\"" + CATALOGUE + "/staging/edit-label" + htmlQuery + "\"", ">Edit label</a>");

        var form = mvc.perform(get(URI.create(path))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(form).contains("<h1>Edit environment label</h1>", "action=\"" + CATALOGUE + "/staging/edit-label" + htmlQuery + "\"",
                "href=\"" + CATALOGUE + htmlQuery + "\">Cancel</a>");
        assertThat(form).contains("<span id=\"environment-id\" class=\"environment-id\">staging</span>");
        assertThat(input(form, "label")).contains("value=\"Payments &amp; &lt;staging&gt;\"");
        assertThat(input(form, "version")).contains("type=\"hidden\"", "value=\"7\"");
    }

    @Test
    void savedLabelAndNewPublicationKeepTheCatalogueSearch() throws Exception {
        when(membership.ownsEnvironment("staging")).thenReturn(true);
        var query = "?page=2&q=staging%20%2B%20QA";
        var destination = CATALOGUE + "/staging" + query;

        mvc.perform(post(URI.create(CATALOGUE + "/staging/edit-label" + query))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7").param("label", "Renamed"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", destination));
        mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", "staging").param("label", "New environment")
                        .param("page", "2").param("q", "staging + QA"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", destination));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableLabelEditorReturnsToTheFilteredCatalogue(boolean saving) throws Exception {
        var search = "staging + QA";
        var entries = List.of(new EnvironmentCatalogue.Environment("reporting", "Reporting staging + QA"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true, false, true)).when(catalogue).list(owner, ORG, 2, search);
        doThrow(new EnvironmentCatalogue.Missing()).when(catalogue).labelForEdit(owner, ORG, "staging");
        doThrow(new EnvironmentCatalogue.Missing()).when(catalogue).editLabel(owner, ORG, "staging", 7, "Unsaved label");
        var query = "?page=2&q=staging%20%2B%20QA";
        var editor = URI.create(CATALOGUE + "/staging/edit-label" + query);
        var request = saving
                ? post(editor).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7").param("label", "Unsaved label")
                : get(editor);

        var error = mvc.perform(request).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertThat(error).contains("<h1>Edit environment label</h1>").doesNotContain("Save label", "Unsaved label");
        var link = Pattern.compile("<a href=\"([^\"]+)\">Return to catalogue</a>").matcher(error);
        assertThat(link.find()).as("return to catalogue link").isTrue();
        var destination = link.group(1).replace("&amp;", "&");
        assertThat(destination).isEqualTo(CATALOGUE + query);
        var returned = mvc.perform(get(URI.create(destination))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(returned).contains("value=\"staging + QA\"", "<span>Page 2</span>", ">Reporting staging + QA (reporting)</a>");
    }

    @Test
    void labelEditorOutageNamesTheEditorAndOffersToRetry() throws Exception {
        doThrow(new MetadataUnavailable()).when(catalogue).labelForEdit(owner, ORG, "staging");

        var html = mvc.perform(get(CATALOGUE + "/staging/edit-label?page=2&q=staging"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<title>Edit environment label · Sotto Access</title>",
                "<h1>Edit environment label</h1>", "Sotto is temporarily unavailable.", "Retry this page");
    }

    @Test
    void failedLabelSaveLinksBackToTheFilteredEditor() throws Exception {
        doThrow(new MetadataUnavailable()).when(catalogue).editLabel(owner, ORG, "staging", 7, "Renamed");
        var editor = CATALOGUE + "/staging/edit-label";
        var html = mvc.perform(post(URI.create(editor + "?page=2&q=staging%20%2B%20QA"))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7").param("label", "Renamed"))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<h1>Edit environment label</h1>",
                "href=\"" + editor + "?page=2&amp;q=staging%20%2B%20QA\">Return to label editor</a>");
    }

    @Test
    void invalidEditKeepsTheDraftAndVersionAndMarksTheLabelField() throws Exception {
        when(membership.ownsEnvironment("staging")).thenReturn(true);
        var draft = "x".repeat(121);
        var html = mvc.perform(post(CATALOGUE + "/staging/edit-label?page=2")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7").param("label", draft))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<p id=\"label-error\" role=\"alert\">",
                "Enter a display label of 1 to 120 characters on one line. Remove 1 character.");
        assertThat(html).contains("<span id=\"environment-id\" class=\"environment-id\">staging</span>");
        assertThat(input(html, "label")).contains("value=\"" + draft + "\"", "aria-invalid=\"true\"",
                "aria-describedby=\"label-error label-help\"");
        assertThat(input(html, "version")).contains("value=\"7\"");
    }

    @Test
    void staleEditShowsTheCurrentLabelAlongsideItsVersion() throws Exception {
        doThrow(new EnvironmentCatalogue.StaleEdit(new EnvironmentCatalogue.PublishedLabel("Corrected label", 8)))
                .when(catalogue).editLabel(owner, ORG, "staging", 7, "Conflicting draft");

        var html = mvc.perform(post(URI.create(CATALOGUE + "/staging/edit-label?page=2&q=staging%20%2B%20QA"))
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("version", "7").param("label", "Conflicting draft"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("The publication changed while you were editing.",
                "action=\"" + CATALOGUE + "/staging/edit-label?page=2&amp;q=staging%20%2B%20QA\"").doesNotContain("Conflicting draft");
        assertThat(html).contains("<span id=\"environment-id\" class=\"environment-id\">staging</span>");
        assertThat(input(html, "label")).contains("value=\"Corrected label\"").doesNotContain("aria-invalid");
        assertThat(input(html, "version")).contains("value=\"8\"");
    }

    @Test
    void initialFormOffersBothEnvironmentFormatsAndDescribesTheLabelHelp() throws Exception {
        var html = mvc.perform(get(CATALOGUE)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("Sotto environment ID or link");
        assertThat(input(html, "label")).contains("aria-describedby=\"label-help\"");
        assertThat(input(html, "environment")).doesNotContain("aria-describedby=", "maxlength=");
        assertThat(html).doesNotContain("aria-invalid=", "id=\"publication-error\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "staging",
            "https://sotto.test/app/orgs/test-org/environments/staging",
            " https://SOTTO.test:443/app/orgs/test-org/environments/staging?tab=history#latest "
    })
    void publishingAnIdOrEnvironmentLinkUsesTheSameEnvironment(String environment) throws Exception {
        when(membership.ownsEnvironment("staging")).thenReturn(true);

        mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", environment).param("label", "Staging"))
                .andExpect(status().isSeeOther())
                .andExpect(header().string("Location", CATALOGUE + "/staging"));
        verify(membership).ownsEnvironment("staging");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://other.test/app/orgs/test-org/environments/staging",
            "https://sotto.test:8443/app/orgs/test-org/environments/staging",
            "http://sotto.test/app/orgs/test-org/environments/staging",
            "https://sotto.test/app/orgs/other-org/environments/staging",
            "https://sotto.test/app/orgs/test-org/members"
    })
    void rejectsLinksOutsideTheConnectedOrganisationEnvironmentPages(String environment) throws Exception {
        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", environment).param("label", "Staging"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<p id=\"publication-error\" role=\"alert\">" + ENVIRONMENT_ERROR + "</p>");
        assertThat(input(html, "environment")).contains("value=\"" + environment + "\"", "aria-invalid=\"true\"");
        verify(membership, never()).ownsEnvironment(anyString());
    }

    @ParameterizedTest
    @MethodSource("rejectedInputs")
    void associatesTheMessageWithOnlyTheRejectedField(String environment, String label, int httpStatus,
            String field, String description, String message) throws Exception {
        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", environment).param("label", label))
                .andExpect(status().is(httpStatus)).andReturn().getResponse().getContentAsString();

        assertThat(html).contains("<p id=\"publication-error\" role=\"alert\">" + message + "</p>", "id=\"label-help\"");
        assertThat(input(html, "environment")).contains("value=\"" + environment + "\"");
        assertThat(input(html, "label")).contains("value=\"" + label + "\"");
        assertThat(input(html, field)).contains("aria-invalid=\"true\"", "aria-describedby=\"" + description + "\"");
        assertThat(input(html, field.equals("environment") ? "label" : "environment"))
                .doesNotContain("aria-invalid=", "publication-error");
    }

    private static Stream<Arguments> rejectedInputs() {
        return Stream.of(
                Arguments.of("invalid id", "Payments", 400, "environment", "publication-error",
                        ENVIRONMENT_ERROR),
                Arguments.of("env", "x".repeat(121), 400, "label", "publication-error label-help",
                        "Enter a display label of 1 to 120 characters on one line. Remove 1 character."),
                Arguments.of("env", "x".repeat(122) + "🌱", 400, "label", "publication-error label-help",
                        "Enter a display label of 1 to 120 characters on one line. Remove 3 characters."),
                Arguments.of("env", "x".repeat(60) + "\n" + "x".repeat(61), 400, "label", "publication-error label-help",
                        "Enter a display label of 1 to 120 characters on one line."),
                Arguments.of("missing", "Payments", 400, "environment", "publication-error",
                        "Sotto could not find that environment in this organisation."),
                Arguments.of("published", "Payments", 409, "environment", "publication-error",
                        "This environment already has a published label."));
    }

    private static String input(String html, String name) {
        return Pattern.compile("<input\\b[^>]*\\bname=\"" + name + "\"[^>]*>").matcher(html)
                .results().map(MatchResult::group).findFirst().orElseThrow();
    }
}
