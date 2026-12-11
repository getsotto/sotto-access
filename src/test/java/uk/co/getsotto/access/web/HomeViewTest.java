package uk.co.getsotto.access.web;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HomeViewTest {
    private MockMvc mvc;

    @BeforeEach
    void configureViews() {
        mvc = homeMvc(true);
    }

    private MockMvc homeMvc(boolean registered) {
        var templates = new ClassLoaderTemplateResolver();
        templates.setPrefix("templates/");
        templates.setSuffix(".html");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(templates);
        var views = new ThymeleafViewResolver();
        views.setTemplateEngine(engine);
        var configured = MockMvcBuilders.standaloneSetup(new HomeController(registered))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setViewResolvers(views)
                .build();
        views.setApplicationContext(configured.getDispatcherServlet().getWebApplicationContext());
        return configured;
    }

    @AfterEach
    void clearIdentity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void signedInMembersCanFindOutHowToRequestAccess() throws Exception {
        var member = new SottoIdentity("https://sotto.test/integrations/access/oidc", "member-alex");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(member, null, List.of()));

        assertThat(home()).contains("To request access, open the published link for the environment you need.",
                "Ask a teammate in your organisation to share it if you do not have it.", member.userId(), "Sign out")
                .doesNotContain("Sotto sign-in has not been enabled");
    }

    @Test
    void signedOutVisitorsCanSignInWhenSottoIsRegistered() throws Exception {
        assertThat(home()).contains("href=\"/oauth2/authorization/sotto\">Sign in with Sotto</a>")
                .doesNotContain("Ask a teammate in your organisation", "Sign out", "Sotto sign-in has not been enabled");
    }

    @Test
    void freshInstallationsExplainHowToEnableSottoSignIn() throws Exception {
        mvc = homeMvc(false);
        assertThat(home()).contains("Sotto sign-in has not been enabled for this installation.",
                        "https://github.com/getsotto/sotto-access#connect-a-self-hosted-sotto-issuer")
                .doesNotContain("/oauth2/authorization/sotto", "Sign out");
    }

    private String home() throws Exception {
        return mvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }
}
