package uk.co.getsotto.access.environments;

import java.util.Arrays;
import java.util.List;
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
import uk.co.getsotto.access.sotto.ConnectionApi.Role;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class ReviewerGroups {
    record Group(UUID id, String label, int size) {}
    record Detail(Group group, List<String> members, long policyVersions, long publishedPolicies, long revision) {}
    private record LockedGroup(String label, long revision) {}
    static final class StaleRevision extends RuntimeException {}
    record Page(UUID attempt, List<Group> groups, Detail selected) {}
    record Draft(String label, String memberIds) {}
    record Preview(int members, long publishedPolicies) {}
    enum Action { PREVIEW, SAVE, DELETE }

    static final class Invalid extends RuntimeException {
        final int status;

        Invalid(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    ReviewerGroups(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
    }

    Page page(SottoIdentity actor, String org, UUID id) {
        Member owner = owner(actor, org);
        return transaction.execute(tx -> {
            connections.lockActive(owner);
            return new Page(owner.activeAttempt(), list(db, owner), id == null ? null : detail(owner, id));
        });
    }

    Preview change(SottoIdentity actor, String org, UUID attempt, UUID id, Long revision, Action action, Draft draft) {
        Member owner = owner(actor, org);
        if (!owner.activeAttempt().equals(attempt)) throw new Invalid(409, "The connection changed. Reload the page and try again.");
        String label = draft.label().strip();
        List<String> members = action == Action.DELETE ? List.of() : validate(owner, label, draft.memberIds());
        return transaction.execute(tx -> {
            connections.lockActive(owner);
            Detail existing = id == null ? null : detail(owner, id);
            if (existing != null && (revision == null || revision != existing.revision())) {
                throw new StaleRevision();
            }
            if (action == Action.PREVIEW) return new Preview(members.size(), existing == null ? 0 : existing.publishedPolicies());
            if (action == Action.DELETE) {
                if (existing == null) throw new Invalid(400, "Choose a reviewer group to delete.");
                if (existing.policyVersions() > 0) throw new Invalid(409, "Policy history references this reviewer group.");
                db.update("DELETE FROM reviewer_groups WHERE (issuer, org_id, group_id) = (?, ?, ?)",
                        owner.issuer(), org, id);
                return null;
            }
            UUID group = id == null ? UUID.randomUUID() : id;
            if (existing == null) {
                db.update("INSERT INTO reviewer_groups (issuer, org_id, group_id, label) VALUES (?, ?, ?, ?)",
                        owner.issuer(), org, group, label);
            } else {
                db.update("UPDATE reviewer_groups SET label = ?, revision = revision + 1 WHERE (issuer, org_id, group_id) = (?, ?, ?)",
                        label, owner.issuer(), org, group);
                db.update("DELETE FROM reviewer_group_members WHERE (issuer, org_id, group_id) = (?, ?, ?)",
                        owner.issuer(), org, group);
            }
            db.batchUpdate("INSERT INTO reviewer_group_members (issuer, org_id, group_id, user_id) VALUES (?, ?, ?, ?)",
                    members.stream().map(user -> new Object[] {owner.issuer(), org, group, user}).toList());
            return null;
        });
    }

    private List<String> validate(Member owner, String label, String memberIds) {
        if (label.isBlank() || label.codePointCount(0, label.length()) > 100
                || label.codePoints().anyMatch(Character::isISOControl)) {
            throw new Invalid(400, "Enter a group name of 1 to 100 characters on one line.");
        }
        var members = Arrays.stream(memberIds.split("\\s+")).filter(id -> !id.isEmpty()).distinct().toList();
        if (members.size() > 50) {
            throw new Invalid(400, "A reviewer group can have up to 50 distinct members.");
        }
        if (members.stream().anyMatch(id -> !ConnectionApi.identifier(id))) {
            throw new Invalid(400, "Enter valid Sotto user IDs separated by spaces or new lines.");
        }
        for (String id : members) {
            try {
                var member = connections.requireMember(owner.org(), new SottoIdentity(owner.issuer(), id));
                if (!member.activeAttempt().equals(owner.activeAttempt())) {
                    throw new Invalid(409, "The connection changed. Reload the page and try again.");
                }
                if (member.scope().role().isAdminOrOwner()) continue;
            } catch (AccessDeniedException denied) {
                // A missing organisation member is ineligible.
            }
            throw new Invalid(400, "Each group member must be a Sotto organisation owner or administrator.");
        }
        return members;
    }

    private Member owner(SottoIdentity actor, String org) {
        Member member = connections.requireMember(org, actor);
        if (member.scope().role() != Role.OWNER) throw new AccessDeniedException("Only organisation owners can manage reviewer groups");
        return member;
    }

    static List<Group> list(JdbcTemplate db, Member member) {
        return db.query("""
                SELECT group_id, label, count(user_id)
                FROM reviewer_groups LEFT JOIN reviewer_group_members USING (issuer, org_id, group_id)
                WHERE issuer = ? AND org_id = ?
                GROUP BY group_id, label ORDER BY lower(label), group_id
                """, (rs, row) -> new Group(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3)),
                member.issuer(), member.org());
    }

    static String lockLabel(JdbcTemplate db, Member member, UUID id) {
        var group = lockGroup(db, member, id);
        return group == null ? null : group.label();
    }

    private static LockedGroup lockGroup(JdbcTemplate db, Member member, UUID id) {
        return db.query("""
                SELECT label, revision FROM reviewer_groups WHERE (issuer, org_id, group_id) = (?, ?, ?) FOR UPDATE
                """, rs -> rs.next() ? new LockedGroup(rs.getString(1), rs.getLong(2)) : null, member.issuer(), member.org(), id);
    }

    private Detail detail(Member member, UUID id) {
        var group = lockGroup(db, member, id);
        if (group == null) throw new Invalid(404, "This reviewer group is unavailable.");
        var members = db.queryForList("""
                SELECT user_id FROM reviewer_group_members WHERE (issuer, org_id, group_id) = (?, ?, ?) ORDER BY user_id
                """, String.class, member.issuer(), member.org(), id);
        return db.query("""
                SELECT count(*), count(*) FILTER (WHERE published AND version = (
                    SELECT max(latest.version) FROM environment_review_policies latest
                    WHERE (latest.issuer, latest.org_id, latest.env_id) = (p.issuer, p.org_id, p.env_id)
                ))
                FROM environment_review_policies p JOIN environment_publications USING (issuer, org_id, env_id)
                WHERE p.issuer = ? AND p.org_id = ? AND reviewer_group_id = ?
                """, rs -> {
                    rs.next();
                    return new Detail(new Group(id, group.label(), members.size()), members, rs.getLong(1), rs.getLong(2), group.revision());
                }, member.issuer(), member.org(), id);
    }
}
