package uk.co.getsotto.access.requests;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.co.getsotto.access.organisations.OrganisationConnections.MetadataUnavailable;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.WorkflowDelegation;

import static uk.co.getsotto.access.requests.WorkflowReadController.bearerToken;
import static uk.co.getsotto.access.requests.WorkflowReadController.browserPath;
import static uk.co.getsotto.access.requests.WorkflowReadController.requestId;

@RestController
@RequestMapping(path = "/api/workflow/{version}", consumes = "application/json", produces = "application/json")
@ConditionalOnProperty(name = {"access.connections.enabled", "access.workflow-api.enabled",
        "access.workflow-actions.enabled"}, havingValue = "true")
class WorkflowActionController {
    private static final int MAX_BODY_BYTES = 8192;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final WorkflowDelegation delegation;
    private final AccessRequests requests;

    WorkflowActionController(WorkflowDelegation delegation, AccessRequests requests) {
        this.delegation = delegation;
        this.requests = requests;
    }

    record ErrorBody(String error) {}
    record ConflictBody(String error, String currentState,
                        @JsonInclude(JsonInclude.Include.NON_NULL) String browserPath) {}
    private static final class UnsupportedVersion extends RuntimeException {}

    @PostMapping("/orgs/{org}/environments/{env}/requests")
    AccessRequests.Open submit(@PathVariable String version, @PathVariable String org, @PathVariable String env,
            HttpServletRequest request) {
        requireVersion(version);
        var actor = delegation.authenticateForAction(bearerToken(request));
        if (!ConnectionApi.identifier(org) || !ConnectionApi.identifier(env)) throw new AccessRequests.WorkflowInvalid();
        UUID key = retryKey(request);
        var payload = read(request, Set.of("reason"));
        return requests.workflowSubmit(actor, org, env, key, text(payload, "reason"));
    }

    @PostMapping("/requests/{id}/actions")
    AccessRequests.Open act(@PathVariable String version, @PathVariable String id, HttpServletRequest request) {
        requireVersion(version);
        var actor = delegation.authenticateForAction(bearerToken(request));
        UUID key = retryKey(request);
        var payload = read(request, Set.of("action", "expectedState", "declineNote"));
        String actionName = text(payload, "action");
        if (actionName == null) throw new AccessRequests.WorkflowInvalid();
        var action = switch (actionName) {
            case "approve" -> AccessRequests.Action.APPROVE;
            case "decline" -> AccessRequests.Action.DECLINE;
            case "withdraw" -> AccessRequests.Action.WITHDRAW;
            default -> throw new AccessRequests.WorkflowInvalid();
        };
        return requests.workflowAct(actor, requestId(id), key, action,
                text(payload, "expectedState"), text(payload, "declineNote"));
    }

    private static void requireVersion(String version) {
        if (!"v1".equals(version)) throw new UnsupportedVersion();
    }

    private static UUID retryKey(HttpServletRequest request) {
        var headers = request.getHeaders("Idempotency-Key");
        if (!headers.hasMoreElements()) throw new AccessRequests.WorkflowInvalid();
        String key = headers.nextElement();
        if (headers.hasMoreElements() || key.length() != 36) throw new AccessRequests.WorkflowInvalid();
        try {
            UUID id = UUID.fromString(key);
            if (id.toString().equalsIgnoreCase(key)) return id;
        } catch (IllegalArgumentException malformed) {
            throw new AccessRequests.WorkflowInvalid();
        }
        throw new AccessRequests.WorkflowInvalid();
    }

    private static JsonNode read(HttpServletRequest request, Set<String> fields) {
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (body.length > MAX_BODY_BYTES) throw new AccessRequests.WorkflowInvalid();
            var value = JSON.readTree(body);
            if (value == null || !value.isObject() || !fields.containsAll(value.propertyNames())) {
                throw new AccessRequests.WorkflowInvalid();
            }
            return value;
        } catch (IOException | JacksonException malformed) {
            throw new AccessRequests.WorkflowInvalid();
        }
    }

    private static String text(JsonNode object, String field) {
        var value = object.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isString()) throw new AccessRequests.WorkflowInvalid();
        return value.asString();
    }

    @ExceptionHandler(WorkflowDelegation.Invalid.class)
    ResponseEntity<ErrorBody> unauthorised() {
        return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(new ErrorBody("invalid_token"));
    }

    @ExceptionHandler({WorkflowDelegation.Unavailable.class, MetadataUnavailable.class,
            DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    ResponseEntity<ErrorBody> unavailable() { return error(503, "unavailable"); }

    @ExceptionHandler({AccessDeniedException.class, AccessRequests.EligibilityDenied.class})
    ResponseEntity<ErrorBody> forbidden() { return error(403, "forbidden"); }

    @ExceptionHandler(AccessRequests.Missing.class)
    ResponseEntity<ErrorBody> missing() { return error(404, "not_found"); }

    @ExceptionHandler(UnsupportedVersion.class)
    ResponseEntity<ErrorBody> unsupported() { return error(404, "unsupported_version"); }

    @ExceptionHandler({AccessRequests.WorkflowInvalid.class, AccessRequests.InvalidDeclineNote.class})
    ResponseEntity<ErrorBody> invalid() { return error(400, "invalid_request"); }

    @ExceptionHandler(AccessRequests.WorkflowConflict.class)
    ResponseEntity<ConflictBody> conflict(AccessRequests.WorkflowConflict conflict, HttpServletRequest request) {
        String path = conflict.browserRequest() == null ? null : browserPath(request, conflict.browserRequest());
        return ResponseEntity.status(409).body(new ConflictBody("conflict", conflict.state(), path));
    }

    private static ResponseEntity<ErrorBody> error(int status, String code) {
        return ResponseEntity.status(status).body(new ErrorBody(code));
    }
}
