ALTER TABLE grant_review_campaigns DROP CONSTRAINT grant_review_campaigns_state_check;
ALTER TABLE grant_review_campaigns ADD CHECK (state IN
    ('WaitingOwnerAuthorisation', 'InReview', 'Completed', 'EvidenceExpired'));

CREATE TABLE grant_review_evidence (
    campaign_id uuid PRIMARY KEY REFERENCES grant_review_campaigns ON DELETE CASCADE,
    fetch_started_at timestamptz NOT NULL,
    fetch_finished_at timestamptz NOT NULL,
    imported_at timestamptz NOT NULL,
    imported_by text NOT NULL,
    environment_count integer NOT NULL CHECK (environment_count > 0),
    grant_count integer NOT NULL CHECK (grant_count >= 0),
    completed_at timestamptz,
    completed_by text,
    CHECK (fetch_started_at <= fetch_finished_at
        AND fetch_finished_at <= imported_at),
    CHECK ((completed_at IS NULL) = (completed_by IS NULL))
);

CREATE INDEX grant_review_evidence_completed ON grant_review_evidence (completed_at)
    WHERE completed_at IS NOT NULL;

CREATE TABLE grant_review_inventory_scopes (
    campaign_id uuid NOT NULL REFERENCES grant_review_evidence ON DELETE CASCADE,
    environment_id text NOT NULL,
    snapshot uuid NOT NULL,
    collection_started_at timestamptz NOT NULL,
    PRIMARY KEY (campaign_id, environment_id)
);

CREATE TABLE grant_review_grants (
    campaign_id uuid NOT NULL,
    grant_id text NOT NULL,
    subject_id text NOT NULL,
    environment_id text NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    revision bigint NOT NULL CHECK (revision > 0),
    assigned_to text,
    PRIMARY KEY (campaign_id, grant_id),
    UNIQUE (campaign_id, environment_id, subject_id),
    FOREIGN KEY (campaign_id, environment_id) REFERENCES grant_review_inventory_scopes ON DELETE CASCADE,
    CHECK (assigned_to IS DISTINCT FROM subject_id)
);

CREATE TABLE grant_review_decisions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    campaign_id uuid NOT NULL,
    grant_id text NOT NULL,
    reviewer_id text NOT NULL,
    decision text NOT NULL CHECK (decision IN ('KEEP', 'INVESTIGATE', 'REMOVE')),
    reason text NOT NULL,
    decided_at timestamptz NOT NULL,
    FOREIGN KEY (campaign_id, grant_id) REFERENCES grant_review_grants ON DELETE CASCADE
);

CREATE INDEX grant_review_decisions_latest ON grant_review_decisions (campaign_id, grant_id, id DESC);

CREATE TABLE grant_review_pending_removals (
    campaign_id uuid NOT NULL REFERENCES grant_review_campaigns ON DELETE CASCADE,
    grant_id text NOT NULL,
    subject_id text NOT NULL,
    environment_id text NOT NULL,
    generation bigint NOT NULL,
    revision bigint NOT NULL,
    recommended_by text NOT NULL,
    recommended_at timestamptz NOT NULL,
    PRIMARY KEY (campaign_id, grant_id)
);
