ALTER TABLE access_requests
    ADD COLUMN requested_end_at timestamptz,
    ADD CONSTRAINT requested_end_is_finite CHECK (isfinite(requested_end_at));

-- The approved end belongs to the immutable decision, independently of any later Sotto grant.
ALTER TABLE request_history
    ADD COLUMN approved_end_at timestamptz,
    ADD CONSTRAINT approved_end_requires_future_approval CHECK (
        approved_end_at IS NULL OR (
            state = 'Approved' AND isfinite(approved_end_at) AND approved_end_at > recorded_at
        )
    );
