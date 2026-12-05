package uk.co.getsotto.access.environments;

import java.util.List;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.sotto.ConnectionApi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CatalogueViewTest {
    private static final String ORG = "test-org";
    private static final String CATALOGUE = "/orgs/" + ORG + "/environments";
    private final SottoIdentity owner = new SottoIdentity("https://sotto.test/integrations/access/oidc", "owner");
    private EnvironmentCatalogue catalogue;
    private MockMvc mvc;

    @BeforeEach
    void configureViews() throws Exception {
        var connections = mock(OrganisationConnections.class);
        var membership = mock(ConnectionApi.Membership.class);
        when(membership.role()).thenReturn(ConnectionApi.Role.OWNER);
        when(connections.requireMember(ORG, owner))
                .thenReturn(new OrganisationConnections.Member(owner.issuer(), ORG, null, membership));
        catalogue = spy(new EnvironmentCatalogue(connections, null, null));
        doReturn(new EnvironmentCatalogue.Page(List.of(), true, false, true)).when(catalogue).list(owner, ORG, 1);
        doThrow(new EnvironmentCatalogue.AlreadyPublished()).when(catalogue).publish(owner, ORG, "published", "Payments");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(owner, null, List.of()));

        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        mvc = MockMvcBuilders.standaloneSetup(new CatalogueController(catalogue))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void singlePageCatalogueSkipsPagination() throws Exception {
        var html = mvc.perform(get(CATALOGUE)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).doesNotContain("aria-label=\"Catalogue pages\"", "<span>Page 1</span>");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void showsTheCurrentCataloguePageIncludingOnTheLastPage(boolean hasNext) throws Exception {
        var entries = List.of(new EnvironmentCatalogue.Environment("staging", "Staging"));
        doReturn(new EnvironmentCatalogue.Page(entries, true, hasNext, true)).when(catalogue).list(owner, ORG, 2);
        var html = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(html).containsSubsequence("<nav aria-label=\"Catalogue pages\">",
                "href=\"" + CATALOGUE + "?page=1\">Previous page</a>", "<span>Page 2</span>", "</nav>");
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
        doReturn(new EnvironmentCatalogue.Page(entries, true, true, true)).when(catalogue).list(owner, ORG, 2);
        var formPage = mvc.perform(get(CATALOGUE).param("page", "2"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(input(formPage, "page")).contains("value=\"2\"");

        var html = mvc.perform(post(CATALOGUE).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("environment", environment).param("label", "Payments").param("page", "2"))
                .andExpect(status().is(environment.equals("published") ? 409 : 400))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains("href=\"" + CATALOGUE + "/staging\"", ">Staging</a>",
                "<span>Page 2</span>", "value=\"" + environment + "\"", "value=\"Payments\"");
    }

    @Test
    void initialFormOnlyDescribesTheLabelHelp() throws Exception {
        var html = mvc.perform(get(CATALOGUE)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(input(html, "label")).contains("aria-describedby=\"label-help\"");
        assertThat(input(html, "environment")).doesNotContain("aria-describedby=");
        assertThat(html).doesNotContain("aria-invalid=", "id=\"publication-error\"");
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
                        "Enter a valid Sotto environment ID."),
                Arguments.of("env", "x".repeat(121), 400, "label", "publication-error label-help",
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
