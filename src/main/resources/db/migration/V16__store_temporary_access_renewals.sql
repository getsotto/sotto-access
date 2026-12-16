CREATE DOMAIN renewal_request_state AS text CHECK (VALUE IN
    ('Pending', 'Approved', 'Declined', 'Withdrawn', 'Fulfilled', 'Superseded', 'Closed'));

CREATE TABLE access_renewal_requests (
    id uuid PRIMARY KEY,
    issuer text NOT NULL,
    org_id text NOT NULL,
    env_id text NOT NULL,
    requester_id text NOT NULL,
    predecessor_request_id uuid REFERENCES access_requests (id) ON DELETE SET NULL,
    grant_generation bigint NOT NULL CHECK (grant_generation > 0),
    deadline_revision bigint NOT NULL CHECK (deadline_revision >= 0),
    grant_end_at timestamptz NOT NULL CHECK (isfinite(grant_end_at)),
    requested_end_at timestamptz NOT NULL CHECK (isfinite(requested_end_at)),
    opened_at timestamptz NOT NULL DEFAULT current_timestamp,
    state renewal_request_state NOT NULL DEFAULT 'Pending',
    FOREIGN KEY (issuer, org_id, env_id) REFERENCES environment_publications ON DELETE CASCADE,
    CHECK (requested_end_at > grant_end_at AND requested_end_at > opened_at)
);

CREATE UNIQUE INDEX one_open_environment_renewal
    ON access_renewal_requests (issuer, org_id, env_id, requester_id)
    WHERE state IN ('Pending', 'Approved');
CREATE INDEX renewals_by_publication ON access_renewal_requests (issuer, org_id, env_id);
CREATE INDEX renewals_by_predecessor ON access_renewal_requests (predecessor_request_id)
    WHERE predecessor_request_id IS NOT NULL;

CREATE TABLE renewal_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    renewal_id uuid NOT NULL REFERENCES access_renewal_requests (id) ON DELETE CASCADE,
    state renewal_request_state NOT NULL,
    actor_id text CHECK (actor_id IS NOT NULL OR state IN ('Fulfilled', 'Superseded', 'Closed')),
    recorded_at timestamptz NOT NULL DEFAULT current_timestamp,
    approved_end_at timestamptz,
    CHECK ((state = 'Approved') = (approved_end_at IS NOT NULL)),
    CHECK (approved_end_at IS NULL OR (isfinite(approved_end_at) AND approved_end_at > recorded_at))
);
CREATE INDEX renewal_history_order ON renewal_history (renewal_id, id);

-- The renewal can expire as a whole. Its reviewed decisions stay immutable while it exists.
CREATE FUNCTION protect_renewal_history() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' AND NOT EXISTS (SELECT FROM access_renewal_requests WHERE id = OLD.renewal_id) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'renewal history is append only';
END;
$$;

CREATE TRIGGER protect_renewal_history BEFORE UPDATE OR DELETE ON renewal_history
    FOR EACH ROW EXECUTE FUNCTION protect_renewal_history();
