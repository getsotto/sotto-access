package uk.co.getsotto.access.requests;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.view.RedirectView;
import uk.co.getsotto.access.environments.CatalogueNavigation;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;

@Controller
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RequestController {
    private static final String CATALOGUE = "/orgs/{org}/environments";
    private static final String ENVIRONMENT = CATALOGUE + "/{environment}";
    private static final String UNPUBLISH = ENVIRONMENT + "/unpublish";
    private static final String DASHBOARD = "/orgs/{org}/dashboard";
    private static final String MY_REQUESTS = "/orgs/{org}/my-requests";
    private static final String MY_COMPLETED = MY_REQUESTS + "/completed";
    private static final String QUEUE = "/orgs/{org}/reviews";
    private static final String AWAITING_GRANT = QUEUE + "/awaiting-grant";
    private static final String NEXT_REVIEW = QUEUE + "/next";
    private static final String HISTORY = "/requests/{id}";
    private static final String ACTIONS = HISTORY + "/actions";
    private static final String PAGE_UNAVAILABLE = "This page is unavailable.";
    private static final String INVALID_END_FORMAT = "Enter an ISO 8601 date and time with a UTC offset.";
    private final AccessRequests requests;

    private final EnvironmentUnpublication unpublication;

    RequestController(AccessRequests requests, EnvironmentUnpublication unpublication) {
        this.requests = requests;
        this.unpublication = unpublication;
    }

    @GetMapping(ENVIRONMENT)
    String intake(@PathVariable String org, @PathVariable String environment,
            @RequestParam(name = "page", defaultValue = "1") int cataloguePage,
            @RequestParam(name = "q", defaultValue = "") String search,
            @AuthenticationPrincipal SottoIdentity actor, Model model,
            HttpServletRequest request, HttpServletResponse response) {
        if (cataloguePage < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var navigation = CatalogueNavigation.from(cataloguePage, search);
        try {
            return environmentPage(org, environment, requests.inspect(actor, org, environment), navigation, model);
        } catch (AccessRequests.Missing failure) {
            return missingEnvironment(org, navigation, request, response, model);
        }
    }

    @GetMapping(UNPUBLISH)
    ModelAndView previewUnpublication(@PathVariable String org, @PathVariable String environment,
            @RequestParam(defaultValue = "1") int page, @RequestParam(name = "q", defaultValue = "") String search,
            @AuthenticationPrincipal SottoIdentity actor) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            return new ModelAndView("unpublish-environment", Map.of(
                    "preview", unpublication.preview(actor, org, environment),
                    "org", org, "environment", environment, "navigation", new CatalogueNavigation(page, search)));
        } catch (AccessRequests.Missing failure) {
            return missingUnpublication(org, CatalogueNavigation.from(page, search));
        }
    }

    @PostMapping(path = UNPUBLISH, consumes = "application/x-www-form-urlencoded")
    ModelAndView unpublish(@PathVariable String org, @PathVariable String environment, @RequestParam long version,
            @RequestParam(defaultValue = "1") int page, @RequestParam(name = "q", defaultValue = "") String search,
            @AuthenticationPrincipal SottoIdentity actor, RedirectAttributes redirect) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        try {
            unpublication.confirm(actor, org, environment, version);
        } catch (AccessRequests.Missing failure) {
            return missingUnpublication(org, CatalogueNavigation.from(page, search));
        } catch (MetadataUnavailable | DataAccessResourceFailureException failure) {
            var preview = new CatalogueNavigation(page, search).path(UNPUBLISH, org, environment);
            return new ModelAndView("catalogue-message", Map.of(
                    "heading", "Unpublish environment",
                    "message", unavailableMessage(failure),
                    "returnPath", preview,
                    "returnLabel", "Return to unpublication preview"), HttpStatus.SERVICE_UNAVAILABLE);
        }
        redirect.addFlashAttribute("unpublished", true);
        var catalogue = new RedirectView(CatalogueNavigation.from(page, search).path(CATALOGUE, org), true);
        catalogue.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(catalogue);
    }

    private ModelAndView missingUnpublication(String org, CatalogueNavigation navigation) {
        return new ModelAndView("catalogue-message", Map.of(
                "heading", "Unpublish environment",
                "message", PAGE_UNAVAILABLE), HttpStatus.NOT_FOUND)
                .addAllObjects(returnToCatalogue(org, navigation));
    }

    @PostMapping(path = ENVIRONMENT + "/requests", consumes = "application/x-www-form-urlencoded")
    String submit(@PathVariable String org, @PathVariable String environment, @RequestParam(required = false) String reason,
            @RequestParam(required = false) String requestedEnd,
            @RequestParam(defaultValue = "0") long policyVersion,
            @RequestParam(name = "page", defaultValue = "1") int cataloguePage,
            @RequestParam(name = "q", defaultValue = "") String search,
            @AuthenticationPrincipal SottoIdentity actor, Model model,
            HttpServletRequest request, HttpServletResponse response) {
        if (cataloguePage < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var navigation = CatalogueNavigation.from(cataloguePage, search);
        AccessRequests.Page page;
        try {
            try {
                var end = parseEnd(requestedEnd);
                page = requests.submit(actor, org, environment, reason, end, policyVersion);
            } catch (RequestReviewPolicy.Changed changed) {
                page = requests.inspect(actor, org, environment);
                model.addAttribute("submissionError", changed.getMessage());
                model.addAttribute("reason", reason);
                model.addAttribute("requestedEnd", requestedEnd);
                response.setStatus(409);
                return environmentPage(org, environment, page, navigation, model);
            } catch (DateTimeParseException invalid) {
                page = requests.inspect(actor, org, environment);
                model.addAttribute("requestEndError", INVALID_END_FORMAT);
                model.addAttribute("reason", reason);
                model.addAttribute("requestedEnd", requestedEnd);
                response.setStatus(400);
                return environmentPage(org, environment, page, navigation, model);
            }
        } catch (AccessRequests.Missing failure) {
            return missingEnvironment(org, navigation, request, response, model);
        } catch (MetadataUnavailable | DataAccessResourceFailureException failure) {
            model.addAttribute("returnPath", navigation.path(ENVIRONMENT, org, environment));
            model.addAttribute("returnLabel", "Return to environment");
            return message(request, response, model, 503, unavailableMessage(failure));
        }
        if (page.open() != null) {
            response.setStatus(303);
            response.setHeader("Location", navigation.path(HISTORY, page.open().id()));
            return null;
        }
        if (page.problem() != null) {
            model.addAttribute("reason", reason);
            model.addAttribute("requestedEnd", requestedEnd);
            if (requestedEnd != null && !requestedEnd.isBlank()) model.addAttribute("submissionError", page.problem());
        }
        response.setStatus(page.problem() == null ? 409 : 400);
        return environmentPage(org, environment, page, navigation, model);
    }

    private String missingEnvironment(String org, CatalogueNavigation navigation,
            HttpServletRequest request, HttpServletResponse response, Model model) {
        model.addAllAttributes(returnToCatalogue(org, navigation));
        return missing(request, response, model);
    }

    private Map<String, String> returnToCatalogue(String org, CatalogueNavigation navigation) {
        return Map.of("returnPath", navigation.path(CATALOGUE, org), "returnLabel", "Return to catalogue");
    }

    private String environmentPage(String org, String environment, AccessRequests.Page page,
            CatalogueNavigation navigation, Model model) {
        model.addAttribute("org", org);
        model.addAttribute("environment", environment);
        model.addAttribute("page", page);
        model.addAttribute("navigation", navigation);
        return "published-environment";
    }

    @GetMapping(DASHBOARD)
    String dashboard(@PathVariable String org, @AuthenticationPrincipal SottoIdentity actor, Model model) {
        model.addAttribute("dashboard", requests.dashboard(actor, org));
        model.addAttribute("org", org);
        return "organisation-dashboard";
    }

    @GetMapping(MY_REQUESTS)
    String myRequests(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        return ownRequests(org, page, actor, model, false);
    }

    @GetMapping(MY_COMPLETED)
    String myCompleted(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        return ownRequests(org, page, actor, model, true);
    }

    private String ownRequests(String org, int page, SottoIdentity actor, Model model, boolean completed) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        model.addAttribute("requests", requests.ownRequests(actor, org, page, completed));
        model.addAttribute("org", org);
        model.addAttribute("page", page);
        model.addAttribute("completed", completed);
        return "my-requests";
    }

    @GetMapping(QUEUE)
    String queue(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        return queuePage(org, page, actor, model, false);
    }

    @GetMapping(AWAITING_GRANT)
    String awaitingGrant(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        return queuePage(org, page, actor, model, true);
    }

    private String queuePage(String org, int page, SottoIdentity actor, Model model, boolean awaitingGrant) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        model.addAttribute("queue", awaitingGrant ? requests.awaitingGrant(actor, org, page) : requests.queue(actor, org, page));
        model.addAttribute("awaitingGrant", awaitingGrant);
        model.addAttribute("page", page);
        model.addAttribute("org", org);
        return "review-queue";
    }

    @GetMapping(NEXT_REVIEW)
    String nextReview(@PathVariable String org, @AuthenticationPrincipal SottoIdentity actor) {
        var queue = requests.queue(actor, org, 1);
        if (!queue.reviewAllowed() || queue.entries().isEmpty()) return "redirect:" + QUEUE;
        return "redirect:/requests/" + queue.entries().getFirst().id();
    }

    @PostMapping(path = ACTIONS, consumes = "application/x-www-form-urlencoded")
    String act(@PathVariable UUID id, @RequestParam String action, @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "q", defaultValue = "") String search, @RequestParam(required = false) String declineNote,
            @RequestParam(required = false) String approvedEnd, @AuthenticationPrincipal SottoIdentity actor,
            HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes redirect) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var decision = switch (action) {
            case "approve" -> AccessRequests.Action.APPROVE;
            case "decline" -> AccessRequests.Action.DECLINE;
            case "withdraw" -> AccessRequests.Action.WITHDRAW;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
        var navigation = CatalogueNavigation.from(page, decision == AccessRequests.Action.WITHDRAW ? search : "");
        var history = navigation.path(HISTORY, id);
        try {
            var end = decision == AccessRequests.Action.APPROVE ? parseEnd(approvedEnd) : null;
            boolean changed = end == null ? requests.act(actor, id, decision, declineNote)
                    : requests.act(actor, id, decision, declineNote, end);
            if (!changed) {
                String notice = decision == AccessRequests.Action.WITHDRAW
                        ? "Access skipped your withdrawal because the request had already changed."
                        : "Access skipped your decision because the request had already changed.";
                redirect.addFlashAttribute("requestActionNotice", notice);
            }
        } catch (DateTimeParseException | AccessRequests.InvalidTemporaryEnd invalid) {
            response.setStatus(400);
            model.addAttribute("approvalEndError", invalid instanceof DateTimeParseException
                    ? INVALID_END_FORMAT : invalid.getMessage());
            model.addAttribute("approvedEnd", approvedEnd);
            return detail(id, page, null, null, null, "", actor, model);
        } catch (AccessRequests.InvalidDeclineNote invalid) {
            response.setStatus(400);
            model.addAttribute("declineNoteError", invalid.getMessage());
            model.addAttribute("declineNote", declineNote);
            return detail(id, page, null, null, null, "", actor, model);
        } catch (MetadataUnavailable | DataAccessResourceFailureException failure) {
            model.addAttribute("returnPath", history);
            model.addAttribute("returnLabel", "Return to request");
            return message(request, response, model, 503, unavailableMessage(failure));
        }
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:" + history;
    }

    @GetMapping(HISTORY)
    String detail(@PathVariable UUID id, @RequestParam(defaultValue = "1") int page,
            @RequestParam(required = false) Integer awaitingGrantPage,
            @RequestParam(required = false) Integer openPage,
            @RequestParam(required = false) Integer completedPage,
            @RequestParam(name = "q", defaultValue = "") String search,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        if (page < 1 || invalidPage(awaitingGrantPage) || invalidPage(openPage) || invalidPage(completedPage)
                || (openPage != null && completedPage != null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var detail = requests.detail(actor, id);
        model.addAttribute("detail", detail);
        var temporary = detail.temporary();
        if (temporary != null) {
            var submittedAt = detail.history().getFirst().at();
            model.addAttribute("requestedDuration", duration(submittedAt, temporary.requestedEnd()));
            detail.history().stream().filter(event -> "Approved".equals(event.state())).findFirst()
                    .ifPresent(event -> model.addAttribute("approvedDuration", duration(event.at(), temporary.approvedEnd())));
        }
        if (detail.mine()) model.addAttribute("navigation", CatalogueNavigation.from(page, search));
        model.addAttribute("id", id);
        model.addAttribute("page", page);
        model.addAttribute("awaitingGrantPage", awaitingGrantPage);
        model.addAttribute("openPage", openPage);
        model.addAttribute("completedPage", completedPage);
        return "request-detail";
    }

    private static boolean invalidPage(Integer page) {
        return page != null && page < 1;
    }

    private static Instant parseEnd(String input) {
        if (input == null || input.isBlank()) return null;
        var end = OffsetDateTime.parse(input.strip());
        if (end.getYear() < 1 || end.getYear() > 9999) throw new DateTimeParseException(INVALID_END_FORMAT, input, 0);
        return end.toInstant();
    }

    private static String duration(Instant start, Instant end) {
        if (end == null || !end.isAfter(start)) return null;
        var duration = Duration.between(start, end);
        var parts = new StringJoiner(" ");
        if (duration.toDaysPart() > 0) parts.add(duration.toDaysPart() + "d");
        if (duration.toHoursPart() > 0) parts.add(duration.toHoursPart() + "h");
        if (duration.toMinutesPart() > 0) parts.add(duration.toMinutesPart() + "m");
        if (duration.toSecondsPart() > 0) parts.add(duration.toSecondsPart() + "s");
        return parts.length() == 0 ? "less than 1s" : parts.toString();
    }

    @ExceptionHandler({MetadataUnavailable.class, DataAccessResourceFailureException.class})
    String unavailable(HttpServletRequest request, HttpServletResponse response, Model model, RuntimeException failure) {
        model.addAttribute("retryRead", "GET".equals(request.getMethod()));
        return message(request, response, model, 503, unavailableMessage(failure));
    }

    @ExceptionHandler(AccessRequests.EligibilityDenied.class)
    String ineligible(HttpServletRequest request, HttpServletResponse response, Model model) {
        return message(request, response, model, 403, "Your current Sotto Cloud eligibility does not allow this action.");
    }

    @ExceptionHandler(AccessDeniedException.class)
    String forbidden(HttpServletRequest request, HttpServletResponse response, Model model) {
        return message(request, response, model, 403, "You do not have permission for this action.");
    }

    @ExceptionHandler(AccessRequests.Missing.class)
    String missing(HttpServletRequest request, HttpServletResponse response, Model model) {
        return message(request, response, model, 404, PAGE_UNAVAILABLE);
    }

    private static String unavailableMessage(RuntimeException failure) {
        String service = failure instanceof DataAccessResourceFailureException ? "Sotto Access" : "Sotto";
        return service + " is temporarily unavailable. Try again shortly.";
    }

    private String message(HttpServletRequest request, HttpServletResponse response, Model model,
            int status, String message) {
        var route = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        var vars = (Map<?, ?>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        var org = vars == null ? null : vars.get("org");
        var heading = switch (route) {
            case DASHBOARD -> "Organisation dashboard";
            case MY_REQUESTS, MY_COMPLETED -> "My requests";
            case QUEUE, NEXT_REVIEW -> "Review queue";
            case AWAITING_GRANT -> "Awaiting grant";
            case HISTORY, ACTIONS -> "Request history";
            case UNPUBLISH -> "Unpublish environment";
            default -> "Requestable environments";
        };
        response.setStatus(status);
        model.addAttribute("heading", heading);
        if (org != null && (QUEUE.equals(route) || NEXT_REVIEW.equals(route) || AWAITING_GRANT.equals(route))) {
            model.addAttribute("queueOrg", String.valueOf(org));
        }
        model.addAttribute("message", message);
        return "catalogue-message";
    }
}
