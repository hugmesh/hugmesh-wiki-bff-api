-- Record what the snapshot job did for ONE brand, run by run_snapshots.py
-- (hugmesh-generator#1607).
--
-- Run with:  psql -X -q -v ON_ERROR_STOP=1 -v domain=... -v started_at=... ... -f report.sql
-- Every variable is passed, an empty string standing for "none".
--
-- The login wikibff_snapshot may write only the job's own columns of wiki_snapshot_state
-- (the last_* results, current_file, snapshots_json, updated_at) and clear the two requests
-- (column grants in hugmesh-generator's wiki-snapshot-db-role-job.yaml); it never writes the
-- schedule, and never any other table. Its default transaction is read only, so this file
-- opens a READ WRITE one explicitly. A request is cleared only when it was made before this
-- run started, so a Rebuild now pressed mid-run is still there for the next run.
\set ON_ERROR_STOP 1
BEGIN READ WRITE;
SET LOCAL statement_timeout = '30s';

INSERT INTO wiki_snapshot_state AS s
       (domain, last_attempt_at, last_outcome, last_duration_ms,
        last_built_at, last_file, last_pages, last_attachments, last_size_bytes, last_sha256,
        last_failure_at, last_failure_reason, current_file, snapshots_json, updated_at)
VALUES (:'domain', :'started_at'::timestamptz, :'outcome', NULLIF(:'duration_ms', '')::bigint,
        NULLIF(:'built_at', '')::timestamptz, NULLIF(:'file', ''), NULLIF(:'pages', '')::int,
        NULLIF(:'attachments', '')::int, NULLIF(:'size_bytes', '')::bigint, NULLIF(:'sha256', ''),
        CASE WHEN :'outcome' = 'failed' THEN now() END, NULLIF(:'error', ''),
        NULLIF(:'current_file', ''), NULLIF(:'snapshots_json', ''), now())
ON CONFLICT (domain) DO UPDATE SET
       last_attempt_at     = EXCLUDED.last_attempt_at,
       last_outcome        = EXCLUDED.last_outcome,
       last_duration_ms    = EXCLUDED.last_duration_ms,
       last_built_at       = coalesce(EXCLUDED.last_built_at, s.last_built_at),
       last_file           = coalesce(EXCLUDED.last_file, s.last_file),
       last_pages          = coalesce(EXCLUDED.last_pages, s.last_pages),
       last_attachments    = coalesce(EXCLUDED.last_attachments, s.last_attachments),
       last_size_bytes     = coalesce(EXCLUDED.last_size_bytes, s.last_size_bytes),
       last_sha256         = coalesce(EXCLUDED.last_sha256, s.last_sha256),
       last_failure_at     = coalesce(EXCLUDED.last_failure_at, s.last_failure_at),
       last_failure_reason = CASE WHEN EXCLUDED.last_failure_at IS NOT NULL
                                  THEN EXCLUDED.last_failure_reason ELSE s.last_failure_reason END,
       current_file        = coalesce(EXCLUDED.current_file, s.current_file),
       snapshots_json      = coalesce(EXCLUDED.snapshots_json, s.snapshots_json),
       rebuild_requested_at = CASE WHEN s.rebuild_requested_at <= EXCLUDED.last_attempt_at
                                   THEN NULL ELSE s.rebuild_requested_at END,
       rebuild_requested_by = CASE WHEN s.rebuild_requested_at <= EXCLUDED.last_attempt_at
                                   THEN NULL ELSE s.rebuild_requested_by END,
       rollback_requested_file = CASE WHEN :'rollback_done' = '1' AND s.rollback_requested_at <= EXCLUDED.last_attempt_at
                                      THEN NULL ELSE s.rollback_requested_file END,
       rollback_requested_by   = CASE WHEN :'rollback_done' = '1' AND s.rollback_requested_at <= EXCLUDED.last_attempt_at
                                      THEN NULL ELSE s.rollback_requested_by END,
       rollback_requested_at   = CASE WHEN :'rollback_done' = '1' AND s.rollback_requested_at <= EXCLUDED.last_attempt_at
                                      THEN NULL ELSE s.rollback_requested_at END,
       updated_at          = now();

COMMIT;
