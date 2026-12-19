package uk.co.getsotto.access.environments;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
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
import org.springframework.web.servlet.HandlerMapping;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

@Controller
@RequestMapping(CatalogueController.CATALOGUE)
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class CatalogueController {
    static final String CATALOGUE = "/orgs/{org}/environments";
    private static final String REVIEW_POLICY = "/{environment}/review-policy";
    private static final String POLICY_HEADING = "Edit review policy";
    private static final String EDIT_LABEL = "/{environment}/edit-label";
    private static final String CATALOGUE_HEADING = "Requestable environments";
    private static final String EDIT_LABEL_HEADING = "Edit environment label";
    private final EnvironmentCatalogue catalogue;

    CatalogueController(EnvironmentCatalogue catalogue) { this.catalogue = catalogue; }

    @GetMapping
    String catalogue(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "q", defaultValue = "") String query,
            @AuthenticationPrincipal SottoIdentity actor, Model model) throws Failure {
        String search = query.strip();
        var result = catalogue.list(actor, org, page, search);
        model.addAttribute("catalogue", result);
        model.addAttribute("org", org);
        model.addAttribute("page", page);
        model.addAttribute("search", search);
        model.addAttribute("navigation", CatalogueNavigation.from(page, search));
        if (page > 1) model.addAttribute("previousPage", new CatalogueNavigation(page - 1, search).path(CATALOGUE, org));
        if (result.hasNext()) model.addAttribute("nextPage", new CatalogueNavigation(page + 1, search).path(CATALOGUE, org));
        if (page > 2 && result.entries().isEmpty()) {
            model.addAttribute("firstPage", CatalogueNavigation.from(1, search).path(CATALOGUE, org));
        }
        return "catalogue";
    }

    @GetMapping(REVIEW_POLICY)
    String reviewPolicy(@PathVariable String org, @PathVariable String environment,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "") String q,
            @AuthenticationPrincipal SottoIdentity actor, Model model, HttpServletResponse response) throws Failure {
        return policyForm(org, environment, page, q, actor, null, null, "", "1", null, model, response);
    }

    @PostMapping(path = REVIEW_POLICY, consumes = "application/x-www-form-urlencoded")
    String updateReviewPolicy(@PathVariable String org, @PathVariable String environment,
            @RequestParam UUID attempt, @RequestParam long publicationVersion, @RequestParam long version,
            @RequestParam(defaultValue = "") String instructions, @RequestParam String action,
            @RequestParam(required = false) String reviewerThreshold,
            @RequestParam(required = false) UUID reviewerGroupId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "") String q,
            @AuthenticationPrincipal SottoIdentity actor, Model model, HttpServletResponse response) throws Failure {
        EnvironmentCatalogue.PolicyAction operation;
        try {
            operation = EnvironmentCatalogue.PolicyAction.valueOf(action.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return error(response, model, POLICY_HEADING, 400, "Choose a valid review policy action.");
        }
        var token = new EnvironmentCatalogue.PolicyToken(attempt, publicationVersion, version);
        return policyForm(org, environment, page, q, actor, token, operation, instructions, reviewerThreshold == null ? "1" : reviewerThreshold, reviewerGroupId, model, response);
    }

    private String policyForm(String org, String environment, int page, String query, SottoIdentity actor,
            EnvironmentCatalogue.PolicyToken token, EnvironmentCatalogue.PolicyAction action, String instructions, String threshold, UUID reviewerGroupId,
            Model model, HttpServletResponse response) throws Failure {
        EnvironmentCatalogue.validatePage(page);
        var navigation = CatalogueNavigation.from(page, query);
        var editorPath = navigation.path(CATALOGUE + REVIEW_POLICY, org, environment);
        EnvironmentCatalogue.PolicyResult result;
        try {
            result = catalogue.reviewPolicy(actor, org, environment, token, action, instructions, threshold, reviewerGroupId);
        } catch (EnvironmentCatalogue.Missing missing) {
            model.addAttribute("returnPath", navigation.path(CATALOGUE, org));
            model.addAttribute("returnLabel", "Return to catalogue");
            return error(response, model, POLICY_HEADING, 404, "This environment review policy is unavailable.");
        }
        response.setStatus(result.status());
        if (result.status() == 303) {
            response.setHeader("Location", editorPath);
            return null;
        }
        var editor = result.editor();
        model.addAttribute("editorPath", editorPath);
        model.addAttribute("cataloguePath", navigation.path(CATALOGUE, org));
        model.addAttribute("environmentLabel", editor.publication().label());
        model.addAttribute("attempt", editor.attempt());
        model.addAttribute("publicationVersion", editor.publication().version());
        model.addAttribute("version", editor.version());
        model.addAttribute("currentInstructions", editor.instructions());
        model.addAttribute("currentThreshold", editor.threshold());
        model.addAttribute("threshold", result.threshold());
        model.addAttribute("invalidThreshold", result.invalidThreshold());
        model.addAttribute("history", editor.history());
        model.addAttribute("groups", editor.groups());
        model.addAttribute("reviewerGroupId", result.reviewerGroupId());
        model.addAttribute("currentReviewerGroup", editor.reviewerGroupLabel());
        model.addAttribute("invalidGroup", result.invalidGroup());
        model.addAttribute("instructions", result.draft());
        model.addAttribute("problem", result.problem());
        model.addAttribute("invalidInstructions", result.status() == 400 && !result.invalidThreshold() && !result.invalidGroup());
        model.addAttribute("preview", action == EnvironmentCatalogue.PolicyAction.PREVIEW && result.status() == 200);
        return "edit-environment-review-policy";
    }

    @GetMapping(EDIT_LABEL)
    String labelForm(@PathVariable String org, @PathVariable String environment, @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "q", defaultValue = "") String query,
            @AuthenticationPrincipal SottoIdentity actor, Model model, HttpServletResponse response) throws Failure {
        EnvironmentCatalogue.validatePage(page);
        var navigation = CatalogueNavigation.from(page, query);
        try {
            var current = catalogue.labelForEdit(actor, org, environment);
            return labelForm(org, environment, navigation, current.label(), current.version(), model);
        } catch (EnvironmentCatalogue.Missing missing) {
            return missingLabelEditor(org, navigation, response, model);
        }
    }

    @PostMapping(path = EDIT_LABEL, consumes = "application/x-www-form-urlencoded")
    String editLabel(@PathVariable String org, @PathVariable String environment, @RequestParam long version,
            @RequestParam String label, @RequestParam(defaultValue = "1") int page,
            @RequestParam(name = "q", defaultValue = "") String query,
            @AuthenticationPrincipal SottoIdentity actor, Model model, HttpServletResponse response) {
        EnvironmentCatalogue.validatePage(page);
        var navigation = CatalogueNavigation.from(page, query);
        try {
            catalogue.editLabel(actor, org, environment, version, label);
        } catch (EnvironmentCatalogue.InvalidInput invalid) {
            response.setStatus(400);
            model.addAttribute("problem", invalid.getMessage());
            model.addAttribute("invalidLabel", true);
            return labelForm(org, environment, navigation, label, version, model);
        } catch (EnvironmentCatalogue.StaleEdit stale) {
            response.setStatus(409);
            model.addAttribute("problem", "The publication changed while you were editing. Check the current label before saving again.");
            return labelForm(org, environment, navigation, stale.current.label(), stale.current.version(), model);
        } catch (EnvironmentCatalogue.Missing missing) {
            return missingLabelEditor(org, navigation, response, model);
        } catch (Failure | MetadataUnavailable | DataAccessResourceFailureException failure) {
            model.addAttribute("returnPath", navigation.path(CATALOGUE + EDIT_LABEL, org, environment));
            model.addAttribute("returnLabel", "Return to label editor");
            return unavailableError(response, model, EDIT_LABEL_HEADING, failure);
        }
        return showEnvironment(org, environment, navigation, response);
    }

    private String labelForm(String org, String environment, CatalogueNavigation navigation,
            String label, long version, Model model) {
        model.addAttribute("org", org);
        model.addAttribute("environment", environment);
        model.addAttribute("navigation", navigation);
        model.addAttribute("label", label);
        model.addAttribute("version", version);
        return "edit-environment-label";
    }

    private String missingLabelEditor(String org, CatalogueNavigation navigation, HttpServletResponse response, Model model) {
        model.addAttribute("returnPath", navigation.path(CATALOGUE, org));
        model.addAttribute("returnLabel", "Return to catalogue");
        return error(response, model, EDIT_LABEL_HEADING, 404, "This environment label is unavailable.");
    }

    @PostMapping(consumes = "application/x-www-form-urlencoded")
    String publish(@PathVariable String org, @RequestParam String environment, @RequestParam String label,
            @RequestParam(defaultValue = "1") int page, @RequestParam(name = "q", defaultValue = "") String query,
            @AuthenticationPrincipal SottoIdentity actor, Model model, HttpServletResponse response) {
        try {
            return publishAndShowResult(org, environment, label, page, query, actor, model, response);
        } catch (Failure | MetadataUnavailable | DataAccessResourceFailureException failure) {
            model.addAttribute("returnPath", CatalogueNavigation.from(page, query).path(CATALOGUE, org));
            model.addAttribute("returnLabel", "Return to catalogue");
            return unavailableError(response, model, CATALOGUE_HEADING, failure);
        }
    }

    private String publishAndShowResult(String org, String environment, String label, int page, String query,
            SottoIdentity actor, Model model, HttpServletResponse response) throws Failure {
        String environmentId;
        try {
            environmentId = catalogue.publish(actor, org, environment, label);
        } catch (EnvironmentCatalogue.InvalidInput | EnvironmentCatalogue.Missing | EnvironmentCatalogue.AlreadyPublished problem) {
            String view = catalogue(org, page, query, actor, model);
            String message = switch (problem) {
                case EnvironmentCatalogue.Missing ignored -> "Sotto could not find that environment in this organisation.";
                case EnvironmentCatalogue.AlreadyPublished conflict -> conflict.currentLabel == null
                        ? "This environment already has a published label."
                        : "This environment is already published as “%s”.".formatted(conflict.currentLabel);
                default -> problem.getMessage();
            };
            model.addAttribute("problem", message);
            var input = problem instanceof EnvironmentCatalogue.InvalidInput invalid
                    ? invalid.input : EnvironmentCatalogue.Input.ENVIRONMENT;
            model.addAttribute("invalidInput", input.name());
            model.addAttribute("enteredEnvironment", environment);
            model.addAttribute("enteredLabel", label);
            response.setStatus(problem instanceof EnvironmentCatalogue.AlreadyPublished ? 409 : 400);
            return view;
        }
        return showEnvironment(org, environmentId, CatalogueNavigation.from(page, query), response);
    }

    private static String showEnvironment(String org, String environment, CatalogueNavigation navigation,
            HttpServletResponse response) {
        response.setStatus(303);
        response.setHeader("Location", navigation.path(CATALOGUE + "/{environment}", org, environment));
        return null;
    }

    @ExceptionHandler({Failure.class, MetadataUnavailable.class, DataAccessResourceFailureException.class})
    String unavailable(HttpServletRequest request, HttpServletResponse response, Model model, Exception failure) {
        model.addAttribute("retryRead", "GET".equals(request.getMethod()));
        return unavailableError(response, model, heading(request), failure);
    }

    @ExceptionHandler(AccessDeniedException.class)
    String forbidden(HttpServletRequest request, HttpServletResponse response, Model model) {
        return error(response, model, heading(request), 403, "You do not have access to this action or environment.");
    }

    @ExceptionHandler(EnvironmentCatalogue.InvalidInput.class)
    String invalid(EnvironmentCatalogue.InvalidInput invalid, HttpServletRequest request, HttpServletResponse response, Model model) {
        return error(response, model, heading(request), 400, invalid.getMessage());
    }

    private static String heading(HttpServletRequest request) {
        var route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if ((CATALOGUE + REVIEW_POLICY).equals(route)) return POLICY_HEADING;
        return (CATALOGUE + EDIT_LABEL).equals(route) ? EDIT_LABEL_HEADING : CATALOGUE_HEADING;
    }

    private String unavailableError(HttpServletResponse response, Model model, String heading, Exception failure) {
        String message = failure instanceof DataAccessResourceFailureException
                ? "Sotto Access is temporarily unavailable. Try again shortly."
                : "Sotto is temporarily unavailable. Try again shortly.";
        return error(response, model, heading, 503, message);
    }

    private String error(HttpServletResponse response, Model model, String heading, int status, String message) {
        response.setStatus(status);
        model.addAttribute("heading", heading);
        model.addAttribute("message", message);
        return "catalogue-message";
    }
}
