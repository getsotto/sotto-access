package uk.co.getsotto.access.requests;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

record RequestReviewPolicy(Long version, String instructions, int reviewerThreshold, UUID reviewerGroupId) {
    static final RequestReviewPolicy DEFAULT = new RequestReviewPolicy(null, null);
    static final String CHANGED = "The review policy changed. Read the current policy before submitting again.";

    RequestReviewPolicy(Long version, String instructions) {
        this(version, instructions, 1);
    }

    RequestReviewPolicy(Long version, String instructions, int reviewerThreshold) {
        this(version, instructions, reviewerThreshold, null);
    }

    boolean requiresBrowser() {
        return instructions != null || usesReviewerThreshold();
    }

    public boolean usesReviewerThreshold() {
        return reviewerThreshold > 1 || reviewerGroupId != null;
    }

    public long formVersion() {
        return version == null ? 0 : version;
    }

    public String versionLabel() {
        return version == null ? "Built-in default" : "Version " + version;
    }

    static RequestReviewPolicy latest(JdbcTemplate db, String issuer, String org, String env) {
        return db.query("""
                SELECT version, review_instructions, reviewer_threshold, reviewer_group_id FROM environment_review_policies
                WHERE issuer = ? AND org_id = ? AND env_id = ?
                ORDER BY version DESC LIMIT 1
                """, rs -> rs.next() ? readWithGroup(rs, 1) : DEFAULT, issuer, org, env);
    }

    static RequestReviewPolicy read(ResultSet rs, int column) throws SQLException {
        return new RequestReviewPolicy(rs.getObject(column, Long.class), rs.getString(column + 1));
    }

    static RequestReviewPolicy readWithThreshold(ResultSet rs, int column) throws SQLException {
        var policy = read(rs, column);
        return policy.version() == null ? DEFAULT
                : new RequestReviewPolicy(policy.version(), policy.instructions(), rs.getInt(column + 2));
    }

    static RequestReviewPolicy readWithGroup(ResultSet rs, int column) throws SQLException {
        var policy = readWithThreshold(rs, column);
        return new RequestReviewPolicy(policy.version(), policy.instructions(), policy.reviewerThreshold(),
                rs.getObject(column + 3, UUID.class));
    }

    static final class Changed extends RuntimeException {
        Changed() { super(CHANGED); }
    }
}
