CREATE INDEX terminal_renewal_history_by_time ON renewal_history (recorded_at, renewal_id)
    WHERE state NOT IN ('Pending', 'Approved');
