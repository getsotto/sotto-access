package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.view.RedirectView;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;

@Controller
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RenewalController {
    private static final String INTAKE = "/orgs/{org}/environments/{environment}/renewals";
    private static final String QUEUE = "/orgs/{org}/reviews/renewals";
    private static final String DETAIL = "/renewals/{id}";
    private static final String END_FORMAT = "Enter an ISO 8601 date and time with a UTC offset.";
    private final RenewalRequests renewals;

    RenewalController(RenewalRequests renewals) {
        this.renewals = renewals;
    }

    @GetMapping(INTAKE)
    ModelAndView intake(@PathVariable String org, @PathVariable String environment,
            @AuthenticationPrincipal SottoIdentity actor) {
        return intakePage(org, environment, actor);
    }

    @PostMapping(path = INTAKE, consumes = "application/x-www-form-urlencoded")
    ModelAndView submit(@PathVariable String org, @PathVariable String environment,
            @RequestParam(defaultValue = "") String requestedEnd,
            @RequestParam long grantGeneration, @RequestParam long deadlineRevision,
            @RequestParam(defaultValue = "0") long policyVersion,
            @AuthenticationPrincipal SottoIdentity actor) {
        try {
            var id = renewals.submit(actor, org, environment, end(requestedEnd), grantGeneration, deadlineRevision, policyVersion);
            return redirect(id, 1);
        } catch (RequestReviewPolicy.Changed changed) {
            var view = intakePage(org, environment, actor);
            view.setStatus(HttpStatus.CONFLICT);
            return view.addObject("policyError", changed.getMessage()).addObject("requestedEnd", requestedEnd);
        } catch (DateTimeParseException | RenewalRequests.Invalid invalid) {
            var view = intakePage(org, environment, actor);
            view.setStatus(HttpStatus.BAD_REQUEST);
            return view.addObject("endError", validationMessage(invalid)).addObject("requestedEnd", requestedEnd);
        }
    }

    private ModelAndView intakePage(String org, String environment, SottoIdentity actor) {
        return new ModelAndView("renewal-intake", Map.of(
                "org", org, "environment", environment, "intake", renewals.inspect(actor, org, environment)));
    }

    @GetMapping(QUEUE)
    ModelAndView queue(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor) {
        requirePage(page);
        return new ModelAndView("renewal-queue", Map.of("org", org, "page", page, "queue", renewals.queue(actor, org, page)));
    }

    @GetMapping(DETAIL)
    ModelAndView detail(@PathVariable UUID id, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor) {
        requirePage(page);
        return detailPage(id, page, actor);
    }

    @PostMapping(path = DETAIL + "/actions", consumes = "application/x-www-form-urlencoded")
    ModelAndView act(@PathVariable UUID id, @RequestParam String action, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "") String approvedEnd, @AuthenticationPrincipal SottoIdentity actor,
            RedirectAttributes redirect) {
        requirePage(page);
        var decision = switch (action) {
            case "approve" -> AccessRequests.Action.APPROVE;
            case "decline" -> AccessRequests.Action.DECLINE;
            case "withdraw" -> AccessRequests.Action.WITHDRAW;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        };
        try {
            Instant approved = decision == AccessRequests.Action.APPROVE ? end(approvedEnd) : null;
            if (!renewals.act(actor, id, decision, approved)) {
                redirect.addFlashAttribute("renewalNotice", "Access skipped your action because the renewal had already changed.");
            }
            return redirect(id, page);
        } catch (RenewalRequests.ApprovalCheckUnavailable unavailable) {
            var view = detailPage(id, page, actor);
            view.setStatus(HttpStatus.SERVICE_UNAVAILABLE);
            return view.addObject("approvalCheckError",
                    "Your vote is recorded. Reviewer eligibility could not be checked. Try checking approvals again shortly.");
        } catch (DateTimeParseException | RenewalRequests.Invalid invalid) {
            var view = detailPage(id, page, actor);
            view.setStatus(HttpStatus.BAD_REQUEST);
            return view.addObject("endError", validationMessage(invalid)).addObject("approvedEnd", approvedEnd);
        }
    }

    private ModelAndView detailPage(UUID id, int page, SottoIdentity actor) {
        return new ModelAndView("renewal-detail", Map.of("id", id, "page", page, "renewal", renewals.detail(actor, id)));
    }

    private static ModelAndView redirect(UUID id, int page) {
        var target = new RedirectView("/renewals/" + id + (page > 1 ? "?page=" + page : ""), true);
        target.setStatusCode(HttpStatus.SEE_OTHER);
        return new ModelAndView(target);
    }

    private static void requirePage(int page) {
        if (page < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }

    private static Instant end(String input) {
        return OffsetDateTime.parse(input.strip()).toInstant();
    }

    private static String validationMessage(RuntimeException invalid) {
        return invalid instanceof DateTimeParseException ? END_FORMAT : invalid.getMessage();
    }

    @ExceptionHandler(AccessRequests.Missing.class)
    ModelAndView missing() {
        return message(HttpStatus.NOT_FOUND, "This page is unavailable.");
    }

    @ExceptionHandler({AccessRequests.EligibilityDenied.class, AccessDeniedException.class})
    ModelAndView forbidden() {
        return message(HttpStatus.FORBIDDEN, "You do not have permission for this renewal action.");
    }

    @ExceptionHandler({MetadataUnavailable.class, DataAccessResourceFailureException.class})
    ModelAndView unavailable() {
        return message(HttpStatus.SERVICE_UNAVAILABLE, "Renewal details are temporarily unavailable. Try again shortly.");
    }

    private static ModelAndView message(HttpStatus status, String message) {
        return new ModelAndView("catalogue-message", Map.of("heading", "Access renewals", "message", message), status);
    }
}
