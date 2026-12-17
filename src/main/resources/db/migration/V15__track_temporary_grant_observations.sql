ALTER TABLE access_requests
    ADD COLUMN tracked_grant_generation bigint CHECK (tracked_grant_generation > 0),
    ADD COLUMN observed_deadline_status text CHECK (
        observed_deadline_status IN ('permanent', 'scheduled', 'overdue', 'overdue_mismatch', 'mismatch', 'removed', 'unavailable')
    ),
    ADD COLUMN recorded_end_at timestamptz CHECK (isfinite(recorded_end_at));

CREATE INDEX tracked_temporary_requests_due ON access_requests (issuer, next_check_at, id)
    WHERE state = 'Fulfilled' AND tracked_grant_generation IS NOT NULL AND observed_deadline_status <> 'removed';
