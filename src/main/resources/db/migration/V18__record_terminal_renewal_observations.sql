ALTER TABLE access_renewal_requests
    ADD COLUMN observed_status text CHECK (
        observed_status IN ('scheduled', 'overdue', 'permanent', 'removed', 'absent', 'requester_left')
    ),
    ADD COLUMN observed_generation bigint CHECK (observed_generation > 0),
    ADD COLUMN observed_revision bigint CHECK (observed_revision >= 0),
    ADD COLUMN observed_end_at timestamptz CHECK (isfinite(observed_end_at));
