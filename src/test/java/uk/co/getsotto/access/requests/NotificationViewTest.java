
package uk.co.getsotto.access.requests;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import uk.co.getsotto.access.identity.SottoIdentity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NotificationViewTest {
    private final RequestNotifications notifications = mock(RequestNotifications.class);
    private final SottoIdentity actor = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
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
        mvc = MockMvcBuilders.standaloneSetup(new NotificationController(notifications))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views).build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());

        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void browserTitleIdentifiesTheOrganisation() throws Exception {
        for (var org : List.of("team-alpha", "team-beta")) {
            when(notifications.inbox(actor, org, 1))
                    .thenReturn(new RequestNotifications.Inbox(false, List.of(), false, null));

            var html = mvc.perform(get("/orgs/" + org + "/notifications"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();

            assertThat(html).contains(
                    "<title>Notifications · " + org + " · Sotto Access</title>");
        }
    }

    @Test
    void unavailableInboxStillShowsTheOrganisationInTheBrowserTitle() throws Exception {
        when(notifications.inbox(actor, "team-alpha", 1))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException(
                        "fixture database failure"));

        var html = mvc.perform(get("/orgs/team-alpha/notifications"))
                .andExpect(status().isServiceUnavailable())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains(
                "<title>Notifications · team-alpha · Sotto Access</title>",
                "Notifications are temporarily unavailable.");
    }

    @Test
    void deniedInboxStillShowsTheOrganisationInTheBrowserTitle() throws Exception {
        when(notifications.inbox(actor, "team-beta", 1))
                .thenThrow(new org.springframework.security.access.AccessDeniedException(
                        "fixture access denied"));

        var html = mvc.perform(get("/orgs/team-beta/notifications"))
                .andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).contains(
                "<title>Notifications · team-beta · Sotto Access</title>",
                "You do not have permission to view these notifications.");
    }
}
