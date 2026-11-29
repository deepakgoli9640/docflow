-- Hourly housekeeping (TransactionJobs) deletes processed_events markers older than 14 days.

-- ShedLock: with several replicas each scheduled job runs on one at a time.
CREATE TABLE shedlock (
    name        VARCHAR(64)  PRIMARY KEY,
    lock_until  TIMESTAMPTZ  NOT NULL,
    locked_at   TIMESTAMPTZ  NOT NULL,
    locked_by   VARCHAR(255) NOT NULL
);

-- Lets the purge find old markers without scanning the whole table.
CREATE INDEX ix_processed_events_processed_at ON processed_events (processed_at);
