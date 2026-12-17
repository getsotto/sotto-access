package uk.co.getsotto.access.environments;

import java.util.UUID;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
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
@RequestMapping(ReviewerGroupController.GROUPS)
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class ReviewerGroupController {
    static final String GROUPS = "/orgs/{org}/reviewer-groups";
    private final ReviewerGroups groups;

    ReviewerGroupController(ReviewerGroups groups) {
        this.groups = groups;
    }

    @GetMapping
    String show(@PathVariable String org, @RequestParam(required = false) UUID groupId,
            @AuthenticationPrincipal SottoIdentity actor, Model model) {
        return form(org, groups.page(actor, org, groupId), null, model);
    }

    @PostMapping(consumes = "application/x-www-form-urlencoded")
    String change(@PathVariable String org, @RequestParam UUID attempt, @RequestParam(required = false) UUID groupId,
            @RequestParam(required = false) Long revision, @RequestParam(defaultValue = "") String label, @RequestParam(defaultValue = "") String memberIds,
            @RequestParam String action, @AuthenticationPrincipal SottoIdentity actor, Model model,
            HttpServletResponse response) {
        var operation = switch (action) {
            case "preview" -> ReviewerGroups.Action.PREVIEW;
            case "save" -> ReviewerGroups.Action.SAVE;
            case "delete" -> ReviewerGroups.Action.DELETE;
            default -> throw new ReviewerGroups.Invalid(400, "Choose a valid reviewer group action.");
        };
        var draft = new ReviewerGroups.Draft(label, memberIds);
        try {
            var preview = groups.change(actor, org, attempt, groupId, revision, operation, draft);
            if (preview != null) {
                model.addAttribute("preview", preview);
                return draftForm(org, groups.page(actor, org, groupId), draft, attempt, revision, model);
            }
        } catch (ReviewerGroups.StaleRevision stale) {
            response.setStatus(409);
            model.addAttribute("problem", "This reviewer group changed while you were editing it. Review the current group before trying again.");
            return form(org, groups.page(actor, org, groupId), null, model);
        } catch (DuplicateKeyException duplicate) {
            response.setStatus(409);
            model.addAttribute("problem", "A reviewer group already uses that name.");
            return draftForm(org, groups.page(actor, org, groupId), draft, attempt, revision, model);
        } catch (ReviewerGroups.Invalid invalid) {
            if (invalid.status == 404) throw invalid;
            response.setStatus(invalid.status);
            model.addAttribute("problem", invalid.getMessage());
            return draftForm(org, groups.page(actor, org, groupId), draft, attempt, revision, model);
        }
        response.setStatus(303);
        response.setHeader("Location", GROUPS.replace("{org}", org));
        return null;
    }

    private static String draftForm(String org, ReviewerGroups.Page page, ReviewerGroups.Draft draft,
            UUID attempt, Long revision, Model model) {
        String view = form(org, page, draft, model);
        model.addAttribute("attempt", attempt);
        model.addAttribute("revision", revision);
        return view;
    }

    private static String form(String org, ReviewerGroups.Page page, ReviewerGroups.Draft draft, Model model) {
        var selected = page.selected();
        model.addAttribute("org", org);
        model.addAttribute("groups", page.groups());
        model.addAttribute("attempt", page.attempt());
        model.addAttribute("selected", selected);
        model.addAttribute("revision", selected == null ? null : selected.revision());
        model.addAttribute("label", draft != null ? draft.label() : selected == null ? "" : selected.group().label());
        model.addAttribute("memberIds", draft != null ? draft.memberIds() : selected == null ? "" : String.join("\n", selected.members()));
        return "reviewer-groups";
    }

    @ExceptionHandler(ReviewerGroups.Invalid.class)
    String invalid(ReviewerGroups.Invalid invalid, Model model, HttpServletResponse response) {
        return error(model, response, invalid.status, invalid.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    String forbidden(Model model, HttpServletResponse response) {
        return error(model, response, 403, "Only organisation owners can manage reviewer groups.");
    }

    @ExceptionHandler(MetadataUnavailable.class)
    String unavailable(Model model, HttpServletResponse response) {
        return error(model, response, 503, "Sotto is temporarily unavailable. Try again shortly.");
    }

    private static String error(Model model, HttpServletResponse response, int status, String message) {
        response.setStatus(status);
        model.addAttribute("heading", "Reviewer groups");
        model.addAttribute("message", message);
        return "catalogue-message";
    }
}
