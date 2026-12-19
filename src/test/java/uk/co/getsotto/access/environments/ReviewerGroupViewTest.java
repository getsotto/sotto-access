package uk.co.getsotto.access.environments;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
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
import uk.co.getsotto.access.sotto.ConnectionApi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReviewerGroupViewTest {
    private static final String ORG = "test-org";
    private final SottoIdentity owner = new SottoIdentity("https://sotto.test/integrations/access/oidc", "owner");
    private final ConnectionApi.Membership membership = mock(ConnectionApi.Membership.class);
    private ReviewerGroups reviewerGroups;
    private EnvironmentCatalogue catalogue;
    private MockMvc mvc;

    @BeforeEach
    void configureViews() {
        var connections = mock(OrganisationConnections.class);
        when(membership.role()).thenReturn(ConnectionApi.Role.OWNER);
        when(connections.requireMember(ORG, owner))
                .thenReturn(new OrganisationConnections.Member(owner.issuer(), ORG, null, membership));
        reviewerGroups = mock(ReviewerGroups.class);
        catalogue = spy(new EnvironmentCatalogue(connections, null, mock(TransactionTemplate.class)));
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
        mvc = MockMvcBuilders.standaloneSetup(
                        new ReviewerGroupController(reviewerGroups),
                        new CatalogueController(catalogue))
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
    void reviewerGroupsListUsesSingularMemberWordingOnlyForOnePersonGroup() throws Exception {
        var attempt = UUID.randomUUID();
        var groups = List.of(
                new ReviewerGroups.Group(UUID.randomUUID(), "Empty group", 0),
                new ReviewerGroups.Group(UUID.randomUUID(), "Solo reviewer", 1),
                new ReviewerGroups.Group(UUID.randomUUID(), "Core reviewers", 2));
        when(reviewerGroups.page(owner, ORG, null)).thenReturn(new ReviewerGroups.Page(attempt, groups, null));

        var html = mvc.perform(get("/orgs/" + ORG + "/reviewer-groups"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .contains("<span>0 members</span>")
                .contains("<span>1 member</span>")
                .contains("<span>2 members</span>")
                .doesNotContain("<span>1 members</span>");
    }

    @Test
    void reviewPolicyPreviewUsesSingularMemberWordingForOnePersonGroup() throws Exception {
        var attempt = UUID.randomUUID();
        var soloId = UUID.randomUUID();
        var soloGroup = new ReviewerGroups.Group(soloId, "Solo reviewer", 1);
        var editor = new EnvironmentCatalogue.PolicyEditor(
                attempt,
                new EnvironmentCatalogue.PublishedLabel("Payments", 4),
                List.of(),
                List.of(soloGroup));
        var token = new EnvironmentCatalogue.PolicyToken(attempt, 4, 0);
        doReturn(new EnvironmentCatalogue.PolicyResult(editor, "", "1", 200, null, false, soloId, false))
                .when(catalogue)
                .reviewPolicy(owner, ORG, "payments", token, EnvironmentCatalogue.PolicyAction.PREVIEW, "", "1", soloId);

        var html = mvc.perform(post("/orgs/" + ORG + "/environments/payments/review-policy")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("attempt", attempt.toString())
                        .param("publicationVersion", "4")
                        .param("version", "0")
                        .param("action", "preview")
                        .param("instructions", "")
                        .param("reviewerThreshold", "1")
                        .param("reviewerGroupId", soloId.toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html)
                .contains("<span>1 member</span>")
                .doesNotContain("<span>1 members</span>");
    }
}
