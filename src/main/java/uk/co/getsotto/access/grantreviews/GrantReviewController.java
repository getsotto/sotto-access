package uk.co.getsotto.access.grantreviews;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.ConnectionApi.Role;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;

@Controller
@RequestMapping("/orgs/{org}/grant-reviews")
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class GrantReviewController {
    private final GrantReviewSchedules schedules;
    private final GrantReviewCampaigns campaigns;
    private final GrantInventoryCollector collector;
    private final OrganisationConnections connections;
    private final Clock clock;

    GrantReviewController(GrantReviewSchedules schedules, GrantReviewCampaigns campaigns,
            GrantInventoryCollector collector, OrganisationConnections connections, Clock clock) {
        this.schedules = schedules;
        this.campaigns = campaigns;
        this.collector = collector;
        this.connections = connections;
        this.clock = clock;
    }

    @GetMapping
    String show(@PathVariable String org, @AuthenticationPrincipal SottoIdentity actor,
            @RequestParam(defaultValue = "1") int page, Model model) {
        model.addAttribute("org", org);
        model.addAttribute("page", schedules.page(actor, org, page));
        return "grant-review-schedule";
    }

    private String show(String org, SottoIdentity actor, Model model) {
        return show(org, actor, 1, model);
    }

    @PostMapping(consumes = "application/x-www-form-urlencoded")
    String configure(@PathVariable String org, @AuthenticationPrincipal SottoIdentity actor,
            @RequestParam UUID attempt, @RequestParam int intervalDays,
            @RequestParam(defaultValue = "false") boolean enabled, Model model, HttpServletResponse response) {
        try {
            schedules.configure(actor, org, attempt, intervalDays, enabled);
        } catch (IllegalArgumentException invalid) {
            response.setStatus(400);
            model.addAttribute("problem", invalid.getMessage());
            return show(org, actor, model);
        }
        response.setStatus(303);
        response.setHeader("Location", "/orgs/" + org + "/grant-reviews");
        return null;
    }

    @GetMapping("/{campaign}")
    String campaign(@PathVariable String org, @PathVariable UUID campaign,
            @RequestParam(defaultValue = "1") int page, @AuthenticationPrincipal SottoIdentity actor, Model model) {
        if (page < 1 || page > 201) throw new IllegalArgumentException("Invalid campaign page.");
        var member = connections.requireMember(org, actor);
        boolean owner = member.scope().role() == Role.OWNER;
        var view = campaigns.page(actor, org, campaign, (page - 1) * 50);
        model.addAttribute("org", org);
        model.addAttribute("campaign", campaign);
        model.addAttribute("owner", owner);
        model.addAttribute("actor", actor.userId());
        model.addAttribute("page", page);
        model.addAttribute("view", view);
        model.addAttribute("removals", owner ? campaigns.pendingRemovals(actor, org, campaign) : java.util.List.of());
        model.addAttribute("awaitingAuthorisation", owner && "WaitingOwnerAuthorisation".equals(view.state()));
        return "grant-review-campaign";
    }

    @GetMapping("/{campaign}/authorise")
    String authorise(@PathVariable String org, @PathVariable UUID campaign, @RequestParam String environment,
            @AuthenticationPrincipal SottoIdentity actor) {
        campaigns.authorise(actor, org, campaign);
        if (!ConnectionApi.identifier(environment)) throw new IllegalArgumentException("Enter a valid environment ID.");
        return "redirect:" + java.net.URI.create(actor.issuer()).resolve("/app/orgs/" + org + "/environments/"
                + environment + "/grant-inventory/" + campaign);
    }

    @PostMapping(path = "/{campaign}/inventory", consumes = "application/x-www-form-urlencoded")
    String inventory(@PathVariable String org, @PathVariable UUID campaign, @RequestParam String authorisations,
            @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        var owner = campaigns.authorise(actor, org, campaign);
        var tokens = inventoryAuthorisations(authorisations);
        var started = clock.instant();
        var inventories = collector.collect(owner, campaign, actor.userId(), tokens);
        campaigns.importEvidence(actor, org, campaign, new GrantReviewCampaigns.VerifiedEvidence(owner.issuer(), org,
                owner.activeAttempt(), campaign, actor.userId(), tokens.keySet(), started, clock.instant(), inventories));
        return campaignRedirect(org, campaign, response);
    }

    @PostMapping(path = "/{campaign}/decisions", consumes = "application/x-www-form-urlencoded")
    String decide(@PathVariable String org, @PathVariable UUID campaign, @RequestParam String grantId,
            @RequestParam GrantReviewCampaigns.Decision decision, @RequestParam String reason,
            @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        campaigns.decide(actor, org, campaign, grantId, decision, reason);
        return campaignRedirect(org, campaign, response);
    }

    @PostMapping(path = "/{campaign}/assignments", consumes = "application/x-www-form-urlencoded")
    String assign(@PathVariable String org, @PathVariable UUID campaign, @RequestParam String grantId,
            @RequestParam String reviewer, @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        if (!ConnectionApi.identifier(reviewer)) throw new IllegalArgumentException("Enter a valid reviewer ID.");
        campaigns.assign(actor, org, campaign, grantId, reviewer);
        return campaignRedirect(org, campaign, response);
    }

    @PostMapping(path = "/{campaign}/restart", consumes = "application/x-www-form-urlencoded")
    String restart(@PathVariable String org, @PathVariable UUID campaign,
            @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        campaigns.restart(actor, org, campaign);
        return campaignRedirect(org, campaign, response);
    }

    @PostMapping(path = "/{campaign}/complete", consumes = "application/x-www-form-urlencoded")
    String complete(@PathVariable String org, @PathVariable UUID campaign,
            @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        campaigns.complete(actor, org, campaign);
        return campaignRedirect(org, campaign, response);
    }

    @PostMapping(path = "/{campaign}/confirm-removal", consumes = "application/x-www-form-urlencoded")
    String confirmRemoval(@PathVariable String org, @PathVariable UUID campaign, @RequestParam String grantId,
            @AuthenticationPrincipal SottoIdentity actor, HttpServletResponse response) {
        campaigns.confirmRemoval(actor, org, campaign, grantId);
        return campaignRedirect(org, campaign, response);
    }

    private static Map<String, String> inventoryAuthorisations(String submitted) {
        var tokens = new LinkedHashMap<String, String>();
        for (String line : submitted.lines().map(String::strip).filter(value -> !value.isEmpty()).toList()) {
            String[] parts = line.split("\\s+");
            if (parts.length != 2 || !ConnectionApi.identifier(parts[0]) || !parts[1].matches("[A-Za-z0-9_-]{43}")
                    || tokens.putIfAbsent(parts[0], parts[1]) != null || tokens.size() > 10) {
                throw new IllegalArgumentException("Enter each environment ID and Sotto authorisation on a separate line.");
            }
        }
        return tokens;
    }

    private static String campaignRedirect(String org, UUID campaign, HttpServletResponse response) {
        response.setStatus(303);
        response.setHeader("Location", "/orgs/" + org + "/grant-reviews/" + campaign);
        return null;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    String invalid(IllegalArgumentException failure, Model model, HttpServletResponse response) {
        return error(model, response, 400, failure.getMessage());
    }

    @ExceptionHandler(GrantReviewCampaigns.StaleGrant.class)
    String staleGrant(GrantReviewCampaigns.StaleGrant failure, Model model, HttpServletResponse response) {
        return error(model, response, 409, failure.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    String conflict(IllegalStateException failure, Model model, HttpServletResponse response) {
        return error(model, response, 409, "This campaign cannot be changed in its current state.");
    }

    @ExceptionHandler(AccessDeniedException.class)
    String forbidden(Model model, HttpServletResponse response) {
        return error(model, response, 403, "Your current access does not permit this grant review action.");
    }

    @ExceptionHandler(MetadataUnavailable.class)
    String unavailable(Model model, HttpServletResponse response) {
        return error(model, response, 503, "Connection details are temporarily unavailable. Reload the page and try again.");
    }

    private static String error(Model model, HttpServletResponse response, int status, String message) {
        response.setStatus(status);
        model.addAttribute("heading", "Periodic grant reviews");
        model.addAttribute("message", message);
        return "catalogue-message";
    }
}
