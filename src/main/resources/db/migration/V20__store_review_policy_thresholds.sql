ALTER TABLE environment_review_policies
    ADD COLUMN reviewer_threshold smallint NOT NULL DEFAULT 1
        CHECK (reviewer_threshold BETWEEN 1 AND 10);
