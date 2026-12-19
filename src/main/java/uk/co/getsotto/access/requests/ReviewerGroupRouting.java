package uk.co.getsotto.access.requests;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

final class ReviewerGroupRouting {
    private ReviewerGroupRouting() {}

    // Membership writers take an exclusive lock on the same group row before making changes.
    static List<String> members(JdbcTemplate db, String issuer, String org, UUID group, boolean lock) {
        if (group == null) return null;
        if (lock) {
            db.query("SELECT group_id FROM reviewer_groups WHERE (issuer, org_id, group_id) = (?, ?, ?) FOR SHARE",
                    rs -> null, issuer, org, group);
        }
        return db.queryForList("""
                SELECT user_id FROM reviewer_group_members
                WHERE (issuer, org_id, group_id) = (?, ?, ?) ORDER BY user_id
                """, String.class, issuer, org, group);
    }

    static String visibleToReviewer(String groupColumn) {
        return "(" + groupColumn + " IS NULL OR EXISTS (SELECT 1 FROM reviewer_group_members gm"
                + " WHERE (gm.issuer, gm.org_id, gm.group_id, gm.user_id) ="
                + " (r.issuer, r.org_id, " + groupColumn + ", ?)))";
    }
}
