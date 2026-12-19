package uk.co.getsotto.access.environments;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
public class EnvironmentCatalogue {
    private static final int PAGE_SIZE = 12;
    private static final String SCOPED_PUBLICATIONS = """
            FROM environment_publications JOIN available_organisation_connections USING (issuer, org_id)
            WHERE issuer = ? AND org_id = ? AND published AND active_attempt = ?
            """;
    private final OrganisationConnections connections;
    private final JdbcTemplate db;

    private final TransactionTemplate transaction;

    EnvironmentCatalogue(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
    }

    public record Environment(String id, String label) {}
    public record Page(List<Environment> entries, boolean canPublish, boolean canRelabel, boolean canUnpublish,
                       boolean hasNext, boolean reviewer, boolean canManageReviewerGroups) {
        public Page(List<Environment> entries, boolean canPublish, boolean canRelabel, boolean canUnpublish,
                    boolean hasNext, boolean reviewer) {
            this(entries, canPublish, canRelabel, canUnpublish, hasNext, reviewer, false);
        }
    }
    public record WorkflowPage(List<Environment> entries, String nextLabel, String nextId) {}
    private record WorkflowRow(Environment environment, String sortLabel) {}
    private record Management(boolean publish, boolean relabel, boolean unpublish) {
        private static final Management NONE = new Management(false, false, false);
        private static final Management SELF_HOSTED = new Management(true, true, true);
    }
    record PublishedLabel(String label, long version) {}
    static final class Missing extends RuntimeException {}
    static final class StaleEdit extends RuntimeException {
        final PublishedLabel current;

        StaleEdit(PublishedLabel current) {
            this.current = current;
        }
    }

    static final class AlreadyPublished extends RuntimeException {
        final String currentLabel;

        AlreadyPublished(String currentLabel) {
            this.currentLabel = currentLabel;
        }
    }
    enum Input { PAGE, SEARCH, ENVIRONMENT, LABEL }

    static final class InvalidInput extends RuntimeException {
        final Input input;

        InvalidInput(Input input, String message) {
            super(message);
            this.input = input;
        }
    }

    Page list(SottoIdentity actor, String org, int page, String search) throws Failure {
        Member member = connections.requireMember(org, actor);
        validatePage(page);
        if (search.indexOf(0) >= 0) throw new InvalidInput(Input.SEARCH, "Enter a valid environment search term.");
        var rows = db.query("SELECT env_id, label " + SCOPED_PUBLICATIONS + """
                    AND strpos(lower(label), lower(?)) > 0
                ORDER BY lower(label), env_id LIMIT ? OFFSET ?
                """, (rs, index) -> new Environment(rs.getString(1), rs.getString(2)),
                member.issuer(), member.org(), member.activeAttempt(), search, PAGE_SIZE + 1, (long) (page - 1) * PAGE_SIZE);
        var visible = ownedEnvironments(member, rows.stream().limit(PAGE_SIZE).toList());
        Management management = visibleManagement(actor, member);
        // Ownership and policy checks can outlive a purge or rotation.
        return transaction.execute(tx -> {
            connections.lockActive(member);
            return new Page(visible, management.publish(), management.relabel(), management.unpublish(),
                    rows.size() > PAGE_SIZE, member.scope().role().isAdminOrOwner(),
                    member.scope().role() == ConnectionApi.Role.OWNER);
        });
    }

    public WorkflowPage workflowPage(SottoIdentity actor, String org, String afterLabel, String afterId)
            throws Failure {
        if ((afterLabel == null) != (afterId == null)) {
            throw new IllegalArgumentException("Both catalogue sort keys must be supplied together.");
        }
        Member member = connections.requireMember(org, actor);
        var rows = db.query("SELECT env_id, label, lower(label) " + SCOPED_PUBLICATIONS + """
                    AND (CAST(? AS text) IS NULL OR (lower(label), env_id) > (?, ?))
                ORDER BY lower(label), env_id LIMIT ?
                """, (rs, index) -> new WorkflowRow(new Environment(rs.getString(1), rs.getString(2)), rs.getString(3)),
                member.issuer(), member.org(), member.activeAttempt(), afterLabel, afterLabel, afterId, PAGE_SIZE + 1);
        var scanned = rows.stream().limit(PAGE_SIZE).map(WorkflowRow::environment).toList();
        var visible = ownedEnvironments(member, scanned);
        WorkflowRow lastScanned = rows.size() > PAGE_SIZE ? rows.get(PAGE_SIZE - 1) : null;
        return transaction.execute(tx -> {
            connections.lockActive(member);
            return new WorkflowPage(visible, lastScanned == null ? null : lastScanned.sortLabel(),
                    lastScanned == null ? null : lastScanned.environment().id());
        });
    }

    private static List<Environment> ownedEnvironments(Member member, List<Environment> scanned) throws Failure {
        var visible = new ArrayList<Environment>();
        for (Environment environment : scanned) {
            if (member.scope().ownsEnvironment(environment.id())) visible.add(environment);
        }
        return List.copyOf(visible);
    }

    String publish(SottoIdentity actor, String org, String suppliedEnvironment, String suppliedLabel) throws Failure {
        Member member = publicationManager(actor, org, true);
        String environment = publicationEnvironment(member, suppliedEnvironment);
        String label = validateLabel(suppliedLabel);
        requireEnvironmentOwnership(member, environment);

        // Recheck and lock the local connection only for the write, after all network calls.
        // An intervening disconnect or rotation requires a fresh authorisation decision.
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(member);
            int published = db.update("""
                    INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)
                    ON CONFLICT (issuer, org_id, env_id) DO UPDATE
                        SET published = true, label = excluded.label,
                            publication_version = environment_publications.publication_version + 1
                        WHERE NOT environment_publications.published
                    """, member.issuer(), member.org(), environment, label);
            if (published == 0) {
                PublishedLabel existing = find(member, environment);
                if (existing == null || !label.equals(existing.label())) {
                    throw new AlreadyPublished(existing == null ? null : existing.label());
                }
            }
        });
        return environment;
    }

    PublishedLabel labelForEdit(SottoIdentity actor, String org, String environment) throws Failure {
        Member member = publicationManager(actor, org, false);
        requireEnvironmentOwnership(member, environment);
        return transaction.execute(tx -> {
            connections.lockActive(member);
            return requirePublished(member, environment);
        });
    }

    void editLabel(SottoIdentity actor, String org, String environment, long version, String suppliedLabel) throws Failure {
        Member member = publicationManager(actor, org, false);
        requireEnvironmentOwnership(member, environment);
        String label = validateLabel(suppliedLabel);
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(member);
            int updated = db.update("""
                    UPDATE environment_publications
                    SET label = ?, publication_version = publication_version + 1
                    WHERE issuer = ? AND org_id = ? AND env_id = ? AND published AND publication_version = ?
                    """, label, member.issuer(), member.org(), environment, version);
            if (updated == 0) throw new StaleEdit(requirePublished(member, environment));
        });
    }

    record PolicyVersion(long version, String instructions, String author, OffsetDateTime effectiveAt, int threshold, UUID reviewerGroupId, String reviewerGroupLabel) {}

    record PolicyEditor(UUID attempt, PublishedLabel publication, List<PolicyVersion> history,
                        List<ReviewerGroups.Group> groups) {
        UUID reviewerGroupId() { return history.isEmpty() ? null : history.getFirst().reviewerGroupId(); }
        String reviewerGroupLabel() { return history.isEmpty() ? null : history.getFirst().reviewerGroupLabel(); }
        long version() { return history.isEmpty() ? 0 : history.getFirst().version(); }
        String instructions() { return history.isEmpty() ? null : history.getFirst().instructions(); }
        int threshold() { return history.isEmpty() ? 1 : history.getFirst().threshold(); }
    }

    record PolicyToken(UUID attempt, long publicationVersion, long version) {
        boolean matches(PolicyEditor editor) {
            return attempt.equals(editor.attempt()) && publicationVersion == editor.publication().version()
                    && version == editor.version();
        }
    }

    enum PolicyAction { PREVIEW, SAVE, RESET }
    record PolicyResult(PolicyEditor editor, String draft, String threshold, int status, String problem,
                        boolean invalidThreshold, UUID reviewerGroupId, boolean invalidGroup) {}

    PolicyResult reviewPolicy(SottoIdentity actor, String org, String environment, PolicyToken token,
            PolicyAction action, String supplied, String suppliedThreshold, UUID groupId) throws Failure {
        Member member = publicationManager(actor, org, false);
        requireEnvironmentOwnership(member, environment);
        boolean validThreshold = suppliedThreshold.matches("[1-9]|10");
        int threshold = validThreshold ? Integer.parseInt(suppliedThreshold) : 1;
        if (action == PolicyAction.SAVE && (threshold > 1 || groupId != null)) {
            var preview = editPolicy(member, actor, environment, token, PolicyAction.PREVIEW, supplied, suppliedThreshold,
                    threshold, validThreshold, groupId);
            if (preview.status() != 200) return preview;
            // This lookup checks capability. A future requester may have a different pool of eligible reviewers.
            if (!thresholdServiceAvailable(member, actor, environment, threshold)) {
                return new PolicyResult(preview.editor(), supplied, suppliedThreshold, 503,
                        groupId != null
                                ? "Reviewer group routing is currently unavailable. Try again later or select all eligible reviewers."
                                : "Multiple approvals are currently unavailable. Try again later or require one approval.",
                        false, groupId, false);
            }
        }
        return editPolicy(member, actor, environment, token, action, supplied, suppliedThreshold, threshold, validThreshold, groupId);
    }

    private boolean thresholdServiceAvailable(Member member, SottoIdentity actor, String environment, int threshold) {
        if (!connections.cloudPolicyEnabled()) return false;
        try {
            var result = connections.reviewerThreshold(member.org(), member.activeAttempt(), environment,
                    actor.userId(), threshold, List.of());
            return result == ConnectionApi.ReviewerThreshold.SUFFICIENT
                    || result == ConnectionApi.ReviewerThreshold.INSUFFICIENT;
        } catch (OrganisationConnections.MetadataUnavailable unavailable) {
            return false;
        }
    }

    private PolicyResult editPolicy(Member member, SottoIdentity actor, String environment, PolicyToken token,
            PolicyAction action, String supplied, String suppliedThreshold, int threshold, boolean validThreshold, UUID groupId) {
        return transaction.execute(tx -> {
            connections.lockActive(member);
            var publication = db.query("""
                    SELECT label, publication_version FROM environment_publications
                    WHERE issuer = ? AND org_id = ? AND env_id = ? AND published FOR UPDATE
                    """, rs -> rs.next() ? new PublishedLabel(rs.getString(1), rs.getLong(2)) : null,
                    member.issuer(), member.org(), environment);
            if (publication == null) throw new Missing();
            var history = db.query("""
                    SELECT version, review_instructions, author_id, effective_at, reviewer_threshold,
                           reviewer_group_id, g.label
                    FROM environment_review_policies p
                    LEFT JOIN reviewer_groups g ON (g.issuer, g.org_id, g.group_id)
                                                 = (p.issuer, p.org_id, p.reviewer_group_id)
                    WHERE p.issuer = ? AND p.org_id = ? AND env_id = ? ORDER BY version DESC
                    """, (rs, row) -> new PolicyVersion(rs.getLong(1), rs.getString(2), rs.getString(3),
                            rs.getObject(4, OffsetDateTime.class), rs.getInt(5), rs.getObject(6, UUID.class), rs.getString(7)), member.issuer(), member.org(), environment);
            var editor = new PolicyEditor(member.activeAttempt(), publication, history, ReviewerGroups.list(db, member));
            if (token == null) return new PolicyResult(editor, editor.instructions(), Integer.toString(editor.threshold()), 200, null, false, editor.reviewerGroupId(), false);
            if (!token.matches(editor)) {
                return new PolicyResult(editor, supplied, suppliedThreshold, 409,
                        "The review policy or publication changed while you were editing. Check the current policy before saving again.", false, groupId, false);
            }
            if (action != PolicyAction.RESET && !validThreshold) {
                return new PolicyResult(editor, supplied, suppliedThreshold, 400, "Enter a number from 1 to 10.", true, groupId, false);
            }
            UUID selectedGroup = action == PolicyAction.RESET ? null : groupId;
            if (selectedGroup != null && ReviewerGroups.lockLabel(db, member, selectedGroup) == null) {
                return new PolicyResult(editor, supplied, suppliedThreshold, 400,
                        "Choose a reviewer group from this organisation.", false, groupId, true);
            }
            int requiredApprovals = action == PolicyAction.RESET ? 1 : threshold;
            String instructions = action == PolicyAction.RESET ? null : supplied.strip();
            if (instructions != null && ((instructions.isEmpty() && selectedGroup == null) || instructions.codePointCount(0, instructions.length()) > 1000
                    || instructions.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t'))) {
                return new PolicyResult(editor, supplied, suppliedThreshold, 400,
                        "Enter review instructions of 1 to 1,000 characters, or reset to the built-in policy.", false, groupId, false);
            }
            if ("".equals(instructions)) instructions = null;
            if (action == PolicyAction.PREVIEW) return new PolicyResult(editor, instructions, suppliedThreshold, 200, null, false, selectedGroup, false);
            if (!Objects.equals(editor.instructions(), instructions) || editor.threshold() != requiredApprovals
                    || !Objects.equals(editor.reviewerGroupId(), selectedGroup)) {
                db.update("""
                        INSERT INTO environment_review_policies
                            (issuer, org_id, env_id, version, review_instructions, author_id, reviewer_threshold, reviewer_group_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """, member.issuer(), member.org(), environment, editor.version() + 1, instructions, actor.userId(), requiredApprovals, selectedGroup);
            }
            return new PolicyResult(editor, instructions, Integer.toString(requiredApprovals), 303, null, false, selectedGroup, false);
        });
    }

    private Management management(SottoIdentity actor, Member member) {
        if (!member.scope().role().isAdminOrOwner()) return Management.NONE;
        if (!connections.cloudPolicyEnabled()) return Management.SELF_HOSTED;
        var policy = connections.eligibility(member.org(), actor, member.activeAttempt());
        return new Management(policy.publish(), policy.relabel(), policy.unpublish());
    }

    private Management visibleManagement(SottoIdentity actor, Member member) {
        try {
            return management(actor, member);
        } catch (OrganisationConnections.MetadataUnavailable unavailable) {
            return Management.NONE;
        }
    }

    private Member publicationManager(SottoIdentity actor, String org, boolean publishing) {
        Member member = connections.requireMember(org, actor);
        var permissions = management(actor, member);
        if (!(publishing ? permissions.publish() : permissions.relabel())) {
            throw new AccessDeniedException("Your current permissions do not allow this catalogue action");
        }
        return member;
    }

    private static void requireEnvironmentOwnership(Member member, String environment) throws Failure {
        if (!ConnectionApi.identifier(environment) || !member.scope().ownsEnvironment(environment)) throw new Missing();
    }

    private static String publicationEnvironment(Member member, String supplied) {
        String input = supplied == null ? "" : supplied.strip();
        if (ConnectionApi.identifier(input)) return input;
        String id = linkedEnvironmentId(member, input);
        if (ConnectionApi.identifier(id)) return id;
        throw new InvalidInput(Input.ENVIRONMENT,
                "Enter a Sotto environment ID or a link for this organisation on the connected Sotto instance.");
    }

    private static String linkedEnvironmentId(Member member, String input) {
        URI link;
        try {
            link = URI.create(input);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
        URI issuer = URI.create(member.issuer());
        if (!"https".equalsIgnoreCase(link.getScheme()) || link.getHost() == null
                || !link.getHost().equalsIgnoreCase(issuer.getHost()) || httpsPort(link) != httpsPort(issuer)
                || link.getRawUserInfo() != null) {
            return null;
        }
        String prefix = "/app/orgs/" + member.org() + "/environments/";
        String path = link.getRawPath();
        return path.startsWith(prefix) ? path.substring(prefix.length()) : null;
    }

    private static int httpsPort(URI uri) {
        return uri.getPort() < 0 ? 443 : uri.getPort();
    }

    private PublishedLabel requirePublished(Member member, String environment) {
        var publication = find(member, environment);
        if (publication == null) throw new Missing();
        return publication;
    }

    private PublishedLabel find(Member member, String environment) {
        return db.query("""
                SELECT label, publication_version FROM environment_publications
                WHERE issuer = ? AND org_id = ? AND env_id = ? AND published
                """, rs -> rs.next() ? new PublishedLabel(rs.getString(1), rs.getLong(2)) : null,
                member.issuer(), member.org(), environment);
    }

    static void validatePage(int page) {
        if (page < 1) throw new InvalidInput(Input.PAGE, "Choose a valid catalogue page.");
    }

    private static String validateLabel(String supplied) {
        String label = supplied == null ? "" : supplied.strip();
        String requirement = "Enter a display label of 1 to 120 characters on one line.";
        if (label.isEmpty() || label.codePoints().allMatch(Character::isSpaceChar)
                || supplied.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            throw new InvalidInput(Input.LABEL, requirement);
        }
        int excess = label.codePointCount(0, label.length()) - 120;
        if (excess > 0) {
            throw new InvalidInput(Input.LABEL, "%s Remove %d character%s.".formatted(requirement, excess, excess == 1 ? "" : "s"));
        }
        return label;
    }
}
