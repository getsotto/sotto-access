CREATE TABLE reviewer_groups (
    issuer text NOT NULL,
    org_id text NOT NULL,
    group_id uuid NOT NULL,
    label text NOT NULL CHECK (char_length(btrim(label)) BETWEEN 1 AND 100),
    PRIMARY KEY (issuer, org_id, group_id),
    UNIQUE (issuer, org_id, label),
    FOREIGN KEY (issuer, org_id) REFERENCES organisation_connections ON DELETE CASCADE
);

CREATE TABLE reviewer_group_members (
    issuer text NOT NULL,
    org_id text NOT NULL,
    group_id uuid NOT NULL,
    user_id text NOT NULL,
    PRIMARY KEY (issuer, org_id, group_id, user_id),
    FOREIGN KEY (issuer, org_id, group_id) REFERENCES reviewer_groups ON DELETE CASCADE
);

ALTER TABLE environment_review_policies
    ADD COLUMN reviewer_group_id uuid,
    ADD FOREIGN KEY (issuer, org_id, reviewer_group_id)
        REFERENCES reviewer_groups DEFERRABLE INITIALLY DEFERRED;
