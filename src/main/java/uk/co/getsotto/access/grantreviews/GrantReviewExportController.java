package uk.co.getsotto.access.grantreviews;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;

@Controller
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class GrantReviewExportController {
    private final GrantReviewExports exports;
    private final JsonMapper json;

    GrantReviewExportController(GrantReviewExports exports, JsonMapper json) {
        this.exports = exports;
        this.json = json;
    }

    @GetMapping("/orgs/{org}/grant-reviews/{campaign}/export")
    void export(@PathVariable String org, @PathVariable UUID campaign, @AuthenticationPrincipal SottoIdentity actor,
            HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        try {
            exports.write(actor, org, campaign, () -> {
                response.setContentType("application/json");
                response.setHeader("Content-Disposition", "attachment; filename=\"grant-review-evidence.json\"");
                response.setHeader("X-Content-Type-Options", "nosniff");
                try {
                    return json.createGenerator(response.getOutputStream());
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        } catch (AccessDeniedException denied) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
        } catch (MetadataUnavailable unavailable) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }
}
