CREATE TABLE environment_review_policies (
    issuer text NOT NULL,
    org_id text NOT NULL,
    env_id text NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    review_instructions text CHECK (
        review_instructions IS NULL OR char_length(btrim(review_instructions)) BETWEEN 1 AND 1000
    ),
    author_id text NOT NULL,
    effective_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (issuer, org_id, env_id, version),
    FOREIGN KEY (issuer, org_id, env_id) REFERENCES environment_publications ON DELETE CASCADE
);

-- A null reference represents the built-in policy. Existing requests keep that policy.
ALTER TABLE access_requests
    ADD COLUMN review_policy_version bigint,
    ADD FOREIGN KEY (issuer, org_id, env_id, review_policy_version)
        REFERENCES environment_review_policies DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE access_renewal_requests
    ADD COLUMN review_policy_version bigint,
    ADD FOREIGN KEY (issuer, org_id, env_id, review_policy_version)
        REFERENCES environment_review_policies DEFERRABLE INITIALLY DEFERRED;
