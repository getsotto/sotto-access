package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NotificationControllerTest {
    private static final String ORG = "test-org";
    private static final String NOTIFICATIONS = "/orgs/" + ORG + "/notifications";
    private final SottoIdentity actor = new SottoIdentity("https://sotto.test/integrations/access/oidc", "alice");
    private final RequestNotifications notifications = mock(RequestNotifications.class);
    private final NotificationController controller = new NotificationController(notifications);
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
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void eachRequestLinkNamesItsOwnTime() throws Exception {
        var first = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var second = UUID.fromString("00000000-0000-0000-0000-000000000002");
        var approved = UUID.fromString("00000000-0000-0000-0000-000000000003");
        var declined = UUID.fromString("00000000-0000-0000-0000-000000000004");
        when(notifications.inbox(actor, "org", 1)).thenReturn(new RequestNotifications.Inbox(true, List.of(
                new RequestNotifications.Notice(first, "Pending", Instant.parse("2026-12-14T09:00:00Z")),
                new RequestNotifications.Notice(second, "Pending", Instant.parse("2026-12-14T08:30:00Z")),
                new RequestNotifications.Notice(approved, "Approved", Instant.parse("2026-12-13T17:05:00Z")),
                new RequestNotifications.Notice(declined, "Declined", Instant.parse("2026-12-12T23:59:00Z"))),
                false, null));
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));

        var page = views().perform(get("/orgs/org/notifications")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        var links = Pattern.compile("<a href=\"(/requests/[^\"]+)\">(.*?)</a>", Pattern.DOTALL).matcher(page)
                .results().map(link -> link.group(1) + " " + link.group(2).replaceAll("<[^>]+>", "").replaceAll("\\s+", " "))
                .toList();
        assertThat(links).containsExactly(
                "/requests/" + first + " New request to review · 14 Dec 2026, 09:00 UTC",
                "/requests/" + second + " New request to review · 14 Dec 2026, 08:30 UTC",
                "/requests/" + approved + " Your request was approved · 13 Dec 2026, 17:05 UTC",
                "/requests/" + declined + " Your request was declined · 12 Dec 2026, 23:59 UTC");
        assertThat(Pattern.compile("<time ").matcher(page).results().count()).isEqualTo(4);
    }

    private MockMvc views() {
        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(mvc.getDispatcherServlet().getWebApplicationContext());
        return mvc;
    }

    @Test
    void databaseReadFailureKeepsTheOptOutFormAvailable() {
        when(notifications.inbox(actor, "org", 1))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        var result = controller.inbox("org", 1, actor);
        assertThat(result.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(result.getViewName()).isEqualTo("notifications");
        assertThat(result.getModel()).containsEntry("org", "org").containsKey("problem").doesNotContainKey("inbox");
    }

    @Test
    void failedOptOutDoesNotReturnConfirmation() {
        doThrow(new DataAccessResourceFailureException("database unavailable"))
                .when(notifications).setEnabled(actor, "org", false);
        assertThatThrownBy(() -> controller.preference("org", false, actor))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void emptyNinthNotificationPageLinksDirectlyToTheFirstPage() throws Exception {
        when(notifications.inbox(actor, ORG, 9))
                .thenReturn(new RequestNotifications.Inbox(true, List.of(), false, null));

        var html = page(9);

        assertThat(html).containsSubsequence("No notifications on this page.",
                "href=\"" + NOTIFICATIONS + "\">Go to first page</a>",
                "href=\"" + NOTIFICATIONS + "?page=8\">Previous page</a>", "<span>Page 9</span>");
    }

    @Test
    void emptySecondNotificationPageKeepsPreviousWithoutAddingAFirstPageLink() throws Exception {
        when(notifications.inbox(actor, ORG, 2))
                .thenReturn(new RequestNotifications.Inbox(true, List.of(), false, null));

        var html = page(2);

        assertThat(html).contains("href=\"" + NOTIFICATIONS + "?page=1\">Previous page</a>")
                .doesNotContain("Go to first page");
    }

    @Test
    void notificationPageWithEntriesDoesNotShowTheEmptyPageLink() throws Exception {
        var request = UUID.randomUUID();
        when(notifications.inbox(actor, ORG, 9)).thenReturn(new RequestNotifications.Inbox(true,
                List.of(new RequestNotifications.Notice(request, "Approved", Instant.EPOCH)), false, null));

        var html = page(9);

        assertThat(html).contains("href=\"/requests/" + request + "\"")
                .doesNotContain("No notifications on this page.", "Go to first page");
    }

    private String page(int page) throws Exception {
        return mvc.perform(get(NOTIFICATIONS).param("page", Integer.toString(page)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }
}
