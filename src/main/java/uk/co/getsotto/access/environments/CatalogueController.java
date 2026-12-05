package uk.co.getsotto.access.environments;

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
import uk.co.getsotto.access.sotto.SottoClient.Failure;

@Controller
@RequestMapping("/orgs/{org}/environments")
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class CatalogueController {
    private final EnvironmentCatalogue catalogue;

    CatalogueController(EnvironmentCatalogue catalogue) { this.catalogue = catalogue; }

    @GetMapping
    String catalogue(@PathVariable String org, @RequestParam(defaultValue = "1") int page,
            @AuthenticationPrincipal SottoIdentity actor, Model model) throws Failure {
        model.addAttribute("catalogue", catalogue.list(actor, org, page));
        model.addAttribute("org", org);
        model.addAttribute("page", page);
        return "catalogue";
    }

    @PostMapping(consumes = "application/x-www-form-urlencoded")
    String publish(@PathVariable String org, @RequestParam String environment, @RequestParam String label,
            @RequestParam(defaultValue = "1") int page, @AuthenticationPrincipal SottoIdentity actor,
            Model model, HttpServletResponse response) throws Failure {
        try {
            catalogue.publish(actor, org, environment, label);
        } catch (EnvironmentCatalogue.InvalidInput | EnvironmentCatalogue.Missing | EnvironmentCatalogue.AlreadyPublished problem) {
            String view = catalogue(org, page, actor, model);
            String message = switch (problem) {
                case EnvironmentCatalogue.Missing ignored -> "Sotto could not find that environment in this organisation.";
                case EnvironmentCatalogue.AlreadyPublished ignored -> "This environment already has a published label.";
                default -> problem.getMessage();
            };
            model.addAttribute("problem", message);
            var input = problem instanceof EnvironmentCatalogue.InvalidInput invalid
                    ? invalid.input : EnvironmentCatalogue.Input.ENVIRONMENT;
            model.addAttribute("invalidInput", input.name());
            model.addAttribute("enteredId", environment);
            model.addAttribute("enteredLabel", label);
            response.setStatus(problem instanceof EnvironmentCatalogue.AlreadyPublished ? 409 : 400);
            return view;
        }
        response.setStatus(303);
        response.setHeader("Location", "/orgs/" + org + "/environments/" + environment);
        return null;
    }

    @ExceptionHandler({Failure.class, MetadataUnavailable.class})
    String unavailable(HttpServletResponse response, Model model) {
        return error(response, model, 503, "Sotto is temporarily unavailable. Try again shortly.");
    }

    @ExceptionHandler(AccessDeniedException.class)
    String forbidden(HttpServletResponse response, Model model) {
        return error(response, model, 403, "You do not have access to this action or environment.");
    }

    @ExceptionHandler(EnvironmentCatalogue.Missing.class)
    String missing(HttpServletResponse response, Model model) {
        return error(response, model, 404, "This environment is not available for requests.");
    }

    @ExceptionHandler(EnvironmentCatalogue.InvalidInput.class)
    String invalid(EnvironmentCatalogue.InvalidInput invalid, HttpServletResponse response, Model model) {
        return error(response, model, 400, invalid.getMessage());
    }

    private String error(HttpServletResponse response, Model model, int status, String message) {
        response.setStatus(status);
        model.addAttribute("message", message);
        return "catalogue-message";
    }
}
