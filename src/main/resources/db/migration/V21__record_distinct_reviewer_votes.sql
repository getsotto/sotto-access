CREATE TABLE access_reviewer_votes (
    request_id uuid NOT NULL REFERENCES access_requests ON DELETE CASCADE,
    reviewer_id text NOT NULL,
    approved_at timestamptz NOT NULL,
    approved_end_at timestamptz,
    PRIMARY KEY (request_id, reviewer_id)
);

CREATE TABLE renewal_reviewer_votes (
    renewal_id uuid NOT NULL REFERENCES access_renewal_requests ON DELETE CASCADE,
    reviewer_id text NOT NULL,
    approved_at timestamptz NOT NULL,
    approved_end_at timestamptz NOT NULL,
    PRIMARY KEY (renewal_id, reviewer_id)
);
