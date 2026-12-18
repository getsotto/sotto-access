package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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
    private static final String ORG = "test-org";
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
    void requestUpdatesAreHeadedWhenShownWithTheGrantReminder() throws Exception {
        var reviewer = signIn("reviewer");
        var request = UUID.randomUUID();
        when(notifications.inbox(reviewer, ORG, 1)).thenReturn(new RequestNotifications.Inbox(
                true,
                List.of(new RequestNotifications.Notice(request, "Pending", Instant.EPOCH)),
                false,
                new RequestNotifications.GrantDigest(LocalDate.of(2026, 12, 17), 1)));

        assertThat(notificationsPage()).containsSubsequence(
                "<h2>Grants awaiting follow-up</h2>",
                "<h2>Request updates</h2>",
                "href=\"/requests/" + request + "\"",
                "New request to review");
    }

    @Test
    void anEmptyInboxHasNoRequestUpdatesHeading() throws Exception {
        var reviewer = signIn("reviewer");
        when(notifications.inbox(reviewer, ORG, 1)).thenReturn(
                new RequestNotifications.Inbox(true, List.of(), false, null),
                new RequestNotifications.Inbox(true, List.of(), false,
                        new RequestNotifications.GrantDigest(LocalDate.of(2026, 12, 17), 2)));

        assertThat(notificationsPage())
                .contains("No notifications on this page.")
                .doesNotContain("<h2>Request updates</h2>");
        assertThat(notificationsPage())
                .contains("<h2>Grants awaiting follow-up</h2>")
                .doesNotContain("<h2>Request updates</h2>", "No notifications on this page.");
    }

    private static SottoIdentity signIn(String user) {
        var identity = new SottoIdentity("https://sotto.test/integrations/access/oidc", user);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(identity, null, List.of()));
        return identity;
    }

    private String notificationsPage() throws Exception {
        return mvc.perform(get("/orgs/" + ORG + "/notifications"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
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
