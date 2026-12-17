CREATE TABLE grant_review_schedules (
    issuer text NOT NULL,
    org_id text NOT NULL,
    active_attempt uuid NOT NULL,
    interval_days integer NOT NULL CHECK (interval_days BETWEEN 1 AND 365),
    next_due_at timestamptz,
    configured_by text NOT NULL,
    configured_at timestamptz NOT NULL,
    PRIMARY KEY (issuer, org_id),
    FOREIGN KEY (issuer, org_id) REFERENCES organisation_connections ON DELETE CASCADE
);

CREATE INDEX grant_review_schedules_due ON grant_review_schedules (issuer, next_due_at) WHERE next_due_at IS NOT NULL;

CREATE TABLE grant_review_campaigns (
    id uuid PRIMARY KEY,
    issuer text NOT NULL,
    org_id text NOT NULL,
    active_attempt uuid NOT NULL,
    scheduled_for timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    state text NOT NULL CHECK (state = 'WaitingOwnerAuthorisation'),
    UNIQUE (issuer, org_id, active_attempt, scheduled_for),
    FOREIGN KEY (issuer, org_id) REFERENCES organisation_connections ON DELETE CASCADE
);
