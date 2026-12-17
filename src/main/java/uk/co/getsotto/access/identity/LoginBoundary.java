package uk.co.getsotto.access.identity;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

/** Keep navigation local to Access and bind the callback to its registered external URL. */
final class LoginBoundary extends OncePerRequestFilter {
    static final String RETURN_PATH = LoginBoundary.class.getName() + ".returnPath";
    private static final String REQUEST_ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final String REQUEST_PATH = "/requests/" + REQUEST_ID;
    private static final String RENEWAL_PATH = "/renewals/" + REQUEST_ID;
    private static final String IDENTIFIER = "[A-Za-z0-9_-]{1,128}";
    private static final String ORGANISATION = "/orgs/" + IDENTIFIER + "/";
    private static final String PAGE_NUMBER = "0*([1-9][0-9]{0,9})";
    /** Request history keeps the list page it was opened from, so its back link can return there. */
    private static final List<String> LIST_PAGES = List.of("awaitingGrantPage", "openPage", "completedPage");
    private static final Pattern PAGE_VALUE = Pattern.compile(PAGE_NUMBER);
    private static final Pattern SEARCH_RETURN_PATH = Pattern.compile(
            "(?:" + REQUEST_PATH + "|" + ORGANISATION + "environments(?:/" + IDENTIFIER + "(?:/(?:edit-label|review-policy|unpublish))?)?)");
    private static final Pattern CATALOGUE_SEARCH_RETURN = Pattern.compile(
            SEARCH_RETURN_PATH.pattern() + "[?](?:page=" + PAGE_NUMBER + "&)?q=(?:[A-Za-z0-9._~-]|%[0-9A-Fa-f]{2})++");
    private static final Pattern REQUEST_HISTORY = Pattern.compile(REQUEST_PATH);
    private static final Pattern LIST_PAGE_RETURN =
            Pattern.compile(REQUEST_PATH + "[?](?:" + String.join("|", LIST_PAGES) + ")=" + PAGE_NUMBER);
    private static final Pattern UNPAGINATED_ORGANISATION_PATH = Pattern.compile(ORGANISATION + "(?:connection|dashboard|reviews/next|reviewer-groups|grant-reviews/" + REQUEST_ID + "/export)");
    private static final Pattern CAMPAIGN_AUTHORISE = Pattern.compile(
            ORGANISATION + "grant-reviews/" + REQUEST_ID + "/authorise");
    private static final Pattern CAMPAIGN_AUTHORISE_RETURN = Pattern.compile(
            CAMPAIGN_AUTHORISE.pattern() + "[?]environment=" + IDENTIFIER);
    private static final Pattern REVIEWER_GROUP_EDIT = Pattern.compile(
            ORGANISATION + "reviewer-groups[?]groupId=" + REQUEST_ID);
    private static final Pattern PATH_WITH_OPTIONAL_PAGE = Pattern.compile(
            "(?:" + REQUEST_PATH + "|" + RENEWAL_PATH + "|" + ORGANISATION
                    + "(?:reviews(?:/awaiting-grant|/renewals)?|my-requests(?:/completed)?|notifications|grant-reviews(?:/" + REQUEST_ID + ")?|environments(?:/" + IDENTIFIER + "(?:/(?:unpublish|edit-label|review-policy|renewals))?)?))"
                    + "(?:[?]page=" + PAGE_NUMBER + ")?");
    private final SottoRegistration registration;

    LoginBoundary(SottoRegistration registration) {
        this.registration = registration;
    }

    static boolean allowed(String path) {
        if (path == null) return false;
        if ("/".equals(path) || UNPAGINATED_ORGANISATION_PATH.matcher(path).matches()
                || REVIEWER_GROUP_EDIT.matcher(path).matches() || CAMPAIGN_AUTHORISE.matcher(path).matches()
                || CAMPAIGN_AUTHORISE_RETURN.matcher(path).matches()) return true;
        return validPage(PATH_WITH_OPTIONAL_PAGE.matcher(path)) || validPage(LIST_PAGE_RETURN.matcher(path))
                || validPage(CATALOGUE_SEARCH_RETURN.matcher(path));
    }

    private static boolean validPage(Matcher page) {
        return page.matches() && (page.group(1) == null || Long.parseLong(page.group(1)) <= Integer.MAX_VALUE);
    }

    static void startSignIn(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getRequestURI();
        if (!"GET".equals(request.getMethod()) || !allowed(path)) {
            response.sendError(401);
            return;
        }
        boolean requestHistory = REQUEST_HISTORY.matcher(path).matches();
        // Request history itself refuses both, because a request is on only one of the two lists.
        if (requestHistory && request.getParameter("openPage") != null && request.getParameter("completedPage") != null) {
            response.sendError(400);
            return;
        }
        String target = path;
        if (CAMPAIGN_AUTHORISE.matcher(path).matches()) {
            String[] environments = request.getParameterValues("environment");
            if (environments == null || environments.length != 1 || !environments[0].matches(IDENTIFIER)) {
                response.sendError(400);
                return;
            }
            target += "?environment=" + environments[0];
        }
        if (path.endsWith("/reviewer-groups")) {
            String[] groupIds = request.getParameterValues("groupId");
            if (groupIds != null) {
                if (groupIds.length != 1 || !groupIds[0].matches(REQUEST_ID)) {
                    response.sendError(400);
                    return;
                }
                target += "?groupId=" + groupIds[0];
            }
        }
        String listPage = requestHistory
                ? LIST_PAGES.stream().filter(name -> request.getParameterValues(name) != null).findFirst().orElse(null)
                : null;
        if (PATH_WITH_OPTIONAL_PAGE.matcher(path).matches()) {
            String parameter = listPage != null ? listPage : "page";
            String[] pages = request.getParameterValues(parameter);
            if (pages != null) {
                if (pages.length != 1 || !validPage(PAGE_VALUE.matcher(pages[0]))) {
                    response.sendError(400);
                    return;
                }
                target += "?" + parameter + "=" + pages[0];
            }
        }
        if (listPage == null && SEARCH_RETURN_PATH.matcher(path).matches()) {
            String[] searches = request.getParameterValues("q");
            if (searches != null) {
                if (searches.length != 1) {
                    response.sendError(400);
                    return;
                }
                String search = searches[0].strip();
                if (!search.isEmpty()) {
                    target += (target.contains("?") ? "&" : "?") + "q=" + UriUtils.encode(search, StandardCharsets.UTF_8);
                }
            }
        }
        response.sendRedirect("/oauth2/authorization/sotto?returnTo=" + URLEncoder.encode(target, StandardCharsets.UTF_8));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = request.getServletPath();
        if (path.equals("/oauth2/authorization/sotto")) {
            String[] values = request.getParameterValues("returnTo");
            if (!"GET".equals(request.getMethod()) || (values != null && (values.length != 1 || !allowed(values[0])))) {
                response.sendError(400);
                return;
            }
            request.setAttribute(RETURN_PATH, values == null ? "/" : values[0]);
        } else if (path.startsWith("/login/oauth2/code/")) {
            String[] issuer = request.getParameterValues("iss");
            if (!"GET".equals(request.getMethod()) || !registration.callback().equals(URI.create(request.getRequestURL().toString()))
                    || (issuer != null && (issuer.length != 1 || !registration.issuer().toString().equals(issuer[0])))) {
                response.sendError(401);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
