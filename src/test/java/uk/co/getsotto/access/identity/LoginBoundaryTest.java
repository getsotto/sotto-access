package uk.co.getsotto.access.identity;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class LoginBoundaryTest {
    private static final String QUEUE = "/orgs/team/reviews";
    private static final String AWAITING_GRANT = QUEUE + "/awaiting-grant";
    private static final String NEXT_REVIEW = QUEUE + "/next";
    private static final String CATALOGUE = "/orgs/team/environments";
    private static final String ENVIRONMENT = CATALOGUE + "/staging";
    private static final String UNPUBLICATION = ENVIRONMENT + "/unpublish";
    private static final String EDIT_LABEL = ENVIRONMENT + "/edit-label";
    private static final String REQUEST = "/requests/12345678-1234-1234-1234-123456789abc";

    @Test
    void permitsLocalMyRequestsReturnsWithPagination() {
        assertThat(LoginBoundary.allowed("/orgs/test-org/dashboard")).isTrue();
        assertThat(LoginBoundary.allowed("/orgs/test-org/dashboard?page=2")).isFalse();
        assertThat(LoginBoundary.allowed("/orgs/test-org/grant-reviews?page=2")).isTrue();
        assertThat(LoginBoundary.allowed("/orgs/test-org/grant-reviews?page=0")).isFalse();
        assertThat(LoginBoundary.allowed("/orgs/test-org/my-requests")).isTrue();
        assertThat(LoginBoundary.allowed("/orgs/test-org/my-requests/completed?page=2")).isTrue();
        assertThat(LoginBoundary.allowed("/orgs/test-org/my-requests/completed?page=0")).isFalse();
        assertThat(LoginBoundary.allowed("/orgs/test-org/my-requests/other")).isFalse();
    }

    @Test
    void signInPreservesExactlyOneValidCampaignEnvironment() throws Exception {
        String path = "/orgs/team/grant-reviews/12345678-1234-1234-1234-123456789abc/authorise";
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("environment", "development");
        var response = new MockHttpServletResponse();
        LoginBoundary.startSignIn(request, response);
        assertThat(response.getStatus()).isEqualTo(302);
        String target = path + "?environment=development";
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + target);
        assertThat(LoginBoundary.allowed(target)).isTrue();
        assertThat(LoginBoundary.allowed(target + "&environment=other")).isFalse();
        for (String[] values : List.of(new String[] {"development", "other"}, new String[] {"../other"})) {
            var invalid = new MockHttpServletRequest("GET", path);
            invalid.addParameter("environment", values);
            var rejected = new MockHttpServletResponse();
            LoginBoundary.startSignIn(invalid, rejected);
            assertThat(rejected.getStatus()).isEqualTo(400);
        }
    }

    @Test
    void signInKeepsOnlyAValidUnambiguousReviewerGroup() throws Exception {
        String path = "/orgs/team/reviewer-groups";
        String group = "12345678-1234-1234-1234-123456789abc";
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("groupId", group);
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + path + "?groupId=" + group);

        for (String[] values : List.of(new String[] {group, group}, new String[] {"../other"})) {
            var invalid = new MockHttpServletRequest("GET", path);
            invalid.addParameter("groupId", values);
            var rejected = new MockHttpServletResponse();
            LoginBoundary.startSignIn(invalid, rejected);
            assertThat(rejected.getStatus()).isEqualTo(400);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {ENVIRONMENT + "/renewals", QUEUE + "/renewals", "/renewals/12345678-1234-1234-1234-123456789abc"})
    void signInReturnsToRenewalPages(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("page", "2");
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + path + "?page=2");
        assertThat(LoginBoundary.allowed(path + "?page=2")).isTrue();
        assertThat(LoginBoundary.allowed(path + "/actions")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"awaitingGrantPage", "openPage", "completedPage"})
    void signInCarriesTheListPageOnRequestHistoryOnly(String listPage) throws Exception {
        var request = new MockHttpServletRequest("GET", REQUEST);
        request.addParameter(listPage, "2");
        request.addParameter("q", "staging");
        var response = new MockHttpServletResponse();
        LoginBoundary.startSignIn(request, response);
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + REQUEST + "?" + listPage + "=2");
        assertThat(LoginBoundary.allowed(REQUEST + "?" + listPage + "=2")).isTrue();
        assertThat(LoginBoundary.allowed(CATALOGUE + "?" + listPage + "=2")).isFalse();
        assertThat(LoginBoundary.allowed(REQUEST + "?" + listPage + "=2&q=staging")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"awaitingGrantPage", "openPage", "completedPage"})
    void signInRefusesInvalidOrAmbiguousListPages(String listPage) throws Exception {
        for (String[] pages : List.of(new String[]{"0"}, new String[]{"2147483648"}, new String[]{"1", "2"})) {
            var request = new MockHttpServletRequest("GET", REQUEST);
            request.addParameter(listPage, pages);
            var response = new MockHttpServletResponse();
            LoginBoundary.startSignIn(request, response);
            assertThat(response.getStatus()).isEqualTo(400);
        }
    }

    @Test
    void signInRefusesBothMyRequestsPages() throws Exception {
        var request = new MockHttpServletRequest("GET", REQUEST);
        request.addParameter("openPage", "2");
        request.addParameter("completedPage", "3");
        var response = new MockHttpServletResponse();
        LoginBoundary.startSignIn(request, response);
        assertThat(response.getStatus()).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {CATALOGUE, ENVIRONMENT, EDIT_LABEL, UNPUBLICATION, REQUEST})
    void signInKeepsTheCatalogueSearchAndPage(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("q", "Café + staging & QA");
        request.addParameter("page", "2");
        request.addParameter("unused", "value");
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        String target = path + "?page=2&q=Caf%C3%A9%20%2B%20staging%20%26%20QA";
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + target);
        assertThat(LoginBoundary.allowed(target)).isTrue();
    }

    @Test
    void signInKeepsACatalogueSearchWithoutAPage() throws Exception {
        var request = new MockHttpServletRequest("GET", CATALOGUE);
        request.addParameter("q", "  staging  ");
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        String target = CATALOGUE + "?q=staging";
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + target);
        assertThat(LoginBoundary.allowed(target)).isTrue();
    }

    @Test
    void signInRefusesAnAmbiguousCatalogueSearch() throws Exception {
        var request = new MockHttpServletRequest("GET", CATALOGUE);
        request.addParameter("q", "first", "second");
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getRedirectedUrl()).isNull();
    }

    @Test
    void aCatalogueSearchReturnOnlyAcceptsAnEncodedTermAndAValidPage() {
        for (String target : List.of(CATALOGUE + "?q=two words", CATALOGUE + "?q=bad%2",
                CATALOGUE + "?q=staging&q=prod", CATALOGUE + "?q=staging&unused=1",
                CATALOGUE + "?q=staging#results", CATALOGUE + "?page=0&q=staging",
                CATALOGUE + "?page=2147483648&q=staging")) {
            assertThat(LoginBoundary.allowed(target)).as(target).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, AWAITING_GRANT, NEXT_REVIEW})
    void ignoresCatalogueSearchOnOtherPages(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("q", "staging");
        var response = new MockHttpServletResponse();

        LoginBoundary.startSignIn(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + path);
        assertThat(LoginBoundary.allowed(path + "?q=staging")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, AWAITING_GRANT, CATALOGUE, ENVIRONMENT, UNPUBLICATION, EDIT_LABEL, REQUEST})
    void carriesOnlyThePageIntoSignIn(String path) throws Exception {
        var request = new MockHttpServletRequest("GET", path);
        request.addParameter("page", "2");
        request.addParameter("filter", "old");
        var response = new MockHttpServletResponse();
        LoginBoundary.startSignIn(request, response);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + path + "?page=2");

        assertThat(LoginBoundary.allowed(path + "?page=2")).isTrue();
        assertThat(LoginBoundary.allowed(path + "?page=02")).isTrue();
        assertThat(LoginBoundary.allowed(path + "?page=" + Integer.MAX_VALUE)).isTrue();
        for (String target : List.of(path + "?page=2147483648", path + "?page=2&filter=old",
                "/orgs/team/connection?page=2", "/orgs/team/reviews/staging?page=2", NEXT_REVIEW + "?page=2")) {
            assertThat(LoginBoundary.allowed(target)).as(target).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, AWAITING_GRANT, NEXT_REVIEW, CATALOGUE, ENVIRONMENT, UNPUBLICATION, EDIT_LABEL, REQUEST})
    void keepsTheDefaultDestinationWhenNoPageWasRequested(String path) throws Exception {
        var response = new MockHttpServletResponse();
        LoginBoundary.startSignIn(new MockHttpServletRequest("GET", path), response);
        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(URLDecoder.decode(response.getRedirectedUrl(), StandardCharsets.UTF_8))
                .isEqualTo("/oauth2/authorization/sotto?returnTo=" + path);
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, AWAITING_GRANT, CATALOGUE, ENVIRONMENT, UNPUBLICATION, EDIT_LABEL, REQUEST})
    void refusesAnInvalidOrAmbiguousPageBeforeStartingSignIn(String path) throws Exception {
        for (String[] pages : List.of(new String[]{"0"}, new String[]{"2147483648"}, new String[]{"two"}, new String[]{"2&q=staging"}, new String[]{"1", "2"})) {
            var request = new MockHttpServletRequest("GET", path);
            request.addParameter("page", pages);
            var response = new MockHttpServletResponse();
            LoginBoundary.startSignIn(request, response);
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getRedirectedUrl()).isNull();
        }
    }
}
