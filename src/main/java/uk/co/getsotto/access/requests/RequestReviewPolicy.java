package uk.co.getsotto.access.requests;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.jdbc.core.JdbcTemplate;

record RequestReviewPolicy(Long version, String instructions, int reviewerThreshold) {
    static final RequestReviewPolicy DEFAULT = new RequestReviewPolicy(null, null);
    static final String CHANGED = "The review policy changed. Read the current policy before submitting again.";

    RequestReviewPolicy(Long version, String instructions) {
        this(version, instructions, 1);
    }

    boolean requiresBrowser() {
        return instructions != null || reviewerThreshold > 1;
    }

    public long formVersion() {
        return version == null ? 0 : version;
    }

    public String versionLabel() {
        return version == null ? "Built-in default" : "Version " + version;
    }

    static RequestReviewPolicy latest(JdbcTemplate db, String issuer, String org, String env) {
        return db.query("""
                SELECT version, review_instructions, reviewer_threshold FROM environment_review_policies
                WHERE issuer = ? AND org_id = ? AND env_id = ?
                ORDER BY version DESC LIMIT 1
                """, rs -> rs.next() ? readWithThreshold(rs, 1) : DEFAULT, issuer, org, env);
    }

    static RequestReviewPolicy read(ResultSet rs, int column) throws SQLException {
        return new RequestReviewPolicy(rs.getObject(column, Long.class), rs.getString(column + 1));
    }

    static RequestReviewPolicy readWithThreshold(ResultSet rs, int column) throws SQLException {
        var policy = read(rs, column);
        return policy.version() == null ? DEFAULT
                : new RequestReviewPolicy(policy.version(), policy.instructions(), rs.getInt(column + 2));
    }

    static final class Changed extends RuntimeException {
        Changed() { super(CHANGED); }
    }
}
