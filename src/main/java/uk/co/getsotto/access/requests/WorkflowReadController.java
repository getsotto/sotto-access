package uk.co.getsotto.access.requests;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import uk.co.getsotto.access.environments.EnvironmentCatalogue;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.organisations.WorkflowCursors;
import uk.co.getsotto.access.organisations.WorkflowCursors.Position;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;
import uk.co.getsotto.access.sotto.WorkflowDelegation;

@RestController
@RequestMapping(path = "/api/workflow/{version}", produces = "application/json")
@ConditionalOnProperty(name = {"access.connections.enabled", "access.workflow-api.enabled"}, havingValue = "true")
class WorkflowReadController {
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer) +([A-Za-z0-9_-]{43})");

    private final WorkflowDelegation delegation;
    private final WorkflowCursors cursors;
    private final AccessRequests requests;
    private final EnvironmentCatalogue catalogue;

    WorkflowReadController(WorkflowDelegation delegation, WorkflowCursors cursors, AccessRequests requests,
            EnvironmentCatalogue catalogue) {
        this.delegation = delegation;
        this.cursors = cursors;
        this.requests = requests;
        this.catalogue = catalogue;
    }

    record ErrorBody(String error) {}
    record Page<T>(List<T> items, String nextCursor) {}
    record Environment(String id, String label) {}
    record OwnRequest(UUID id, String label, String environment, String state, Instant submittedAt) {}
    record ApprovalProgress(int required, long recorded) {}
    record Review(UUID id, String label, String requester, Instant submittedAt, Instant approvedAt,
                  @JsonInclude(JsonInclude.Include.NON_NULL) ApprovalProgress approvalProgress) {}
    record Reviews(List<Review> items, String nextCursor, boolean reviewAllowed) {}
    record Transition(String state, String actor, Instant at, String closureReason, String declineNote) {}
    record History(UUID id, String organisation, String environment, String label, String requester, String reason,
                   String state, List<Transition> events,
                   @JsonInclude(JsonInclude.Include.NON_NULL) AccessRequests.Temporary temporaryAccess,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String browserPath,
                   @JsonInclude(JsonInclude.Include.NON_NULL) ApprovalProgress approvalProgress) {}
    private record Scope(SottoIdentity actor, String org, String collection) {}
    private static final class UnsupportedVersion extends RuntimeException {}
    private static final class InvalidInput extends RuntimeException {}

    @GetMapping("/orgs/{org}/environments")
    Page<Environment> environments(@PathVariable String version, @PathVariable String org,
            @RequestParam(required = false) String cursor, HttpServletRequest request) throws Failure {
        var scope = scope(version, org, "environments", request);
        var after = decode(scope, cursor);
        var page = catalogue.workflowPage(scope.actor(), org, after == null ? null : after.sortKey(),
                after == null ? null : after.id());
        return new Page<>(page.entries().stream().map(entry -> new Environment(entry.id(), entry.label())).toList(),
                page.nextId() == null ? null : encode(scope, new Position(page.nextLabel(), page.nextId())));
    }

    @GetMapping("/orgs/{org}/my-requests")
    Page<OwnRequest> myRequests(@PathVariable String version, @PathVariable String org,
            @RequestParam(defaultValue = "open") String state, @RequestParam(required = false) String cursor,
            HttpServletRequest request) {
        var scope = scope(version, org, "my-requests/" + state, request);
        boolean completed = switch (state) {
            case "open" -> false;
            case "completed" -> true;
            default -> throw new InvalidInput();
        };
        var page = requests.workflowOwnRequests(scope.actor(), org, requestPosition(scope, cursor), completed);
        var items = page.entries().stream().map(entry ->
                new OwnRequest(entry.id(), entry.label(), entry.environment(), entry.state(), entry.submittedAt())).toList();
        return new Page<>(items, page.hasNext()
                ? encode(scope, new Position(items.getLast().submittedAt().toString(), items.getLast().id().toString())) : null);
    }

    @GetMapping("/orgs/{org}/reviews")
    Reviews reviews(@PathVariable String version, @PathVariable String org,
            @RequestParam(defaultValue = "pending") String state, @RequestParam(required = false) String cursor,
            HttpServletRequest request) {
        var scope = scope(version, org, "reviews/" + state, request);
        boolean awaiting = switch (state) {
            case "pending" -> false;
            case "awaiting-grant" -> true;
            default -> throw new InvalidInput();
        };
        var page = requests.workflowQueue(scope.actor(), org, requestPosition(scope, cursor), awaiting);
        var items = page.entries().stream().map(entry ->
                new Review(entry.id(), entry.label(), entry.requester(), entry.submittedAt(), entry.approvedAt(),
                        entry.requiredApprovals() > 1 ? new ApprovalProgress(entry.requiredApprovals(), entry.approvalCount()) : null)).toList();
        return new Reviews(items, page.hasNext()
                ? encode(scope, new Position(items.getLast().submittedAt().toString(), items.getLast().id().toString())) : null,
                page.reviewAllowed());
    }

    @GetMapping("/requests/{id}")
    History history(@PathVariable String version, @PathVariable String id, HttpServletRequest request) {
        var actor = actor(version, request);
        UUID requestId = requestId(id);
        var detail = requests.detail(actor, requestId);
        var record = detail.request();
        var events = detail.history().stream().map(event ->
                new Transition(event.state(), event.actor(), event.at(), event.closureReason(), event.declineNote())).toList();
        String path = detail.canReview() && (detail.temporary() != null || record.reviewPolicy().requiresBrowser())
                ? browserPath(request, requestId) : null;
        var progress = detail.reviewProgress();
        var approvals = progress == null ? null : new ApprovalProgress(progress.required(), progress.votes().size());
        return new History(requestId, detail.org(), detail.environmentId(), record.label(), record.requester(),
                record.reason(), record.state(), events, detail.temporary(), path, approvals);
    }

    private Scope scope(String version, String org, String collection, HttpServletRequest request) {
        var actor = actor(version, request);
        if (!ConnectionApi.identifier(org)) throw new InvalidInput();
        return new Scope(actor, org, collection);
    }

    private SottoIdentity actor(String version, HttpServletRequest request) {
        if (!"v1".equals(version)) throw new UnsupportedVersion();
        return delegation.authenticate(bearerToken(request));
    }

    static String bearerToken(HttpServletRequest request) {
        var values = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (!values.hasMoreElements()) throw new WorkflowDelegation.Invalid();
        var bearer = BEARER.matcher(values.nextElement());
        if (values.hasMoreElements() || !bearer.matches()) throw new WorkflowDelegation.Invalid();
        return bearer.group(1);
    }

    static String browserPath(HttpServletRequest request, UUID id) {
        return request.getContextPath() + "/requests/" + id;
    }

    static UUID requestId(String id) {
        try {
            UUID parsed = UUID.fromString(id);
            if (!parsed.toString().equalsIgnoreCase(id)) throw new IllegalArgumentException();
            return parsed;
        } catch (IllegalArgumentException malformed) {
            throw new AccessRequests.Missing();
        }
    }

    private String encode(Scope scope, Position position) {
        return cursors.encode(scope.actor(), scope.org(), scope.collection(), position);
    }

    private Position decode(Scope scope, String cursor) {
        return cursors.decode(scope.actor(), scope.org(), scope.collection(), cursor);
    }

    private AccessRequests.Position requestPosition(Scope scope, String cursor) {
        var position = decode(scope, cursor);
        if (position == null) return null;
        try {
            return new AccessRequests.Position(Instant.parse(position.sortKey()), UUID.fromString(position.id()));
        } catch (DateTimeParseException | IllegalArgumentException malformed) {
            throw new WorkflowCursors.Invalid();
        }
    }

    @ExceptionHandler(WorkflowDelegation.Invalid.class)
    ResponseEntity<ErrorBody> unauthorised() {
        return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(new ErrorBody("invalid_token"));
    }

    @ExceptionHandler({WorkflowDelegation.Unavailable.class, MetadataUnavailable.class,
            DataAccessResourceFailureException.class, CannotCreateTransactionException.class, Failure.class})
    ResponseEntity<ErrorBody> unavailable() { return error(503, "unavailable"); }

    @ExceptionHandler({AccessDeniedException.class, AccessRequests.EligibilityDenied.class})
    ResponseEntity<ErrorBody> forbidden() { return error(403, "forbidden"); }

    @ExceptionHandler(AccessRequests.Missing.class)
    ResponseEntity<ErrorBody> missing() { return error(404, "not_found"); }

    @ExceptionHandler(UnsupportedVersion.class)
    ResponseEntity<ErrorBody> unsupported() { return error(404, "unsupported_version"); }

    @ExceptionHandler({InvalidInput.class, WorkflowCursors.Invalid.class})
    ResponseEntity<ErrorBody> invalid() { return error(400, "invalid_request"); }

    private static ResponseEntity<ErrorBody> error(int status, String code) {
        return ResponseEntity.status(status).body(new ErrorBody(code));
    }
}
