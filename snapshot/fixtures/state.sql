-- wiki_snapshot_state as wiki-bff's Liquibase changelogs 009 and 011 create it, for the
-- control tests (tests/test_run_control.py). Keep in step with
-- src/main/resources/db/changelog/009-wiki-snapshot-state.xml and 011-wiki-snapshot-schedule-saved.xml.
CREATE TABLE wiki_snapshot_state (
  domain                  varchar(64) PRIMARY KEY,
  nightly                 boolean NOT NULL DEFAULT true,
  nightly_hour_utc        smallint NOT NULL DEFAULT 3,
  after_publishes         integer,
  keep_snapshots          smallint NOT NULL DEFAULT 3,
  rebuild_requested_at    timestamp with time zone,
  rebuild_requested_by    varchar(255),
  rollback_requested_file varchar(255),
  rollback_requested_at   timestamp with time zone,
  rollback_requested_by   varchar(255),
  last_attempt_at         timestamp with time zone,
  last_outcome            varchar(16),
  last_duration_ms        bigint,
  last_built_at           timestamp with time zone,
  last_file               varchar(255),
  last_pages              integer,
  last_attachments        integer,
  last_size_bytes         bigint,
  last_sha256             varchar(64),
  last_failure_at         timestamp with time zone,
  last_failure_reason     varchar(500),
  current_file            varchar(255),
  snapshots_json          varchar(16384),
  updated_at              timestamp with time zone NOT NULL DEFAULT now(),
  schedule_saved_at       timestamp with time zone,
  CONSTRAINT ck_wiki_snapshot_state_hour CHECK (nightly_hour_utc BETWEEN 0 AND 23),
  CONSTRAINT ck_wiki_snapshot_state_keep CHECK (keep_snapshots BETWEEN 1 AND 10),
  CONSTRAINT ck_wiki_snapshot_state_after CHECK (after_publishes IS NULL OR after_publishes BETWEEN 1 AND 1000),
  CONSTRAINT ck_wiki_snapshot_state_outcome CHECK (last_outcome IS NULL OR last_outcome IN ('built', 'unchanged', 'failed', 'rolled_back'))
);
