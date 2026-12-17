ALTER TABLE request_history
    ADD COLUMN client_source text CHECK (client_source = 'workflow_api');

CREATE TABLE workflow_action_retries (
    issuer text NOT NULL,
    org_id text NOT NULL,
    actor_id text NOT NULL,
    operation text NOT NULL CHECK (operation IN ('submit', 'withdraw', 'approve', 'decline')),
    retry_key uuid NOT NULL,
    payload_hash bytea NOT NULL CHECK (octet_length(payload_hash) = 32),
    request_id uuid NOT NULL REFERENCES access_requests(id) ON DELETE CASCADE,
    result_state access_request_state NOT NULL,
    PRIMARY KEY (issuer, org_id, actor_id, operation, retry_key)
);
CREATE INDEX workflow_action_retries_request ON workflow_action_retries (request_id);
