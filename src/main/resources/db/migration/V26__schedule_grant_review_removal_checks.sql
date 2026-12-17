ALTER TABLE grant_review_pending_removals
    ADD COLUMN retry_at timestamptz NOT NULL DEFAULT '-infinity';

CREATE INDEX grant_review_pending_removals_retry
    ON grant_review_pending_removals (retry_at, recommended_at, campaign_id, grant_id);
