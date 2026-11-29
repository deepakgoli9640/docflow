-- The hourly purge of processed_events (older than 14 days) uses this instead of a full table scan.
CREATE INDEX ix_processed_events_processed_at ON processed_events (processed_at);
