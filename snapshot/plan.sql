-- What the snapshot job should do this run, read by run_snapshots.py (hugmesh-generator#1607).
--
-- Run with:  psql -X -q -A -t -v ON_ERROR_STOP=1 -f plan.sql
-- Output:    ONE line, a JSON array, one object per brand that has published pages or a
--            waiting request:
--              {"domain", "keep", "rollback_file", "requested", "scheduled", "publishes"}
--            requested  an admin pressed Rebuild now (rebuild_requested_at is set)
--            scheduled  the brand's nightly slot has passed since the job last looked at it
--            publishes  "rebuild after N publishes" is on and N publishes have happened
--                       since the job last looked at it
--            rollback_file  a kept snapshot an admin asked to serve again, or null
--
-- wiki_snapshot_state (changelog 009) holds the settings; a brand with no row takes the
-- column defaults: nightly at 03:00 UTC, keep 3, no publish trigger. The nightly slot rule
-- is the same as WikiOfflineService.nextScheduled, which the admin console shows.
--
-- It only reads, in one READ ONLY transaction, like export.sql.
\set ON_ERROR_STOP 1
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '60s';

WITH brands AS (
    SELECT DISTINCT domain FROM wiki_page WHERE is_published AND published_html IS NOT NULL
    UNION
    SELECT domain FROM wiki_snapshot_state
     WHERE rebuild_requested_at IS NOT NULL OR rollback_requested_file IS NOT NULL
), settings AS (
    SELECT b.domain,
           coalesce(st.nightly, true)         AS nightly,
           coalesce(st.nightly_hour_utc, 3)   AS hour_utc,
           st.after_publishes,
           coalesce(st.keep_snapshots, 3)     AS keep,
           st.rebuild_requested_at,
           st.rollback_requested_file,
           st.last_attempt_at,
           date_trunc('day', now() AT TIME ZONE 'UTC')
             + make_interval(hours => coalesce(st.nightly_hour_utc, 3)) AS today_slot_utc
      FROM brands b
      LEFT JOIN wiki_snapshot_state st ON st.domain = b.domain
), slotted AS (
    SELECT s.*,
           (CASE WHEN s.today_slot_utc > (now() AT TIME ZONE 'UTC')
                 THEN s.today_slot_utc - interval '1 day'
                 ELSE s.today_slot_utc END) AT TIME ZONE 'UTC' AS latest_slot
      FROM settings s
)
SELECT coalesce(json_agg(json_build_object(
           'domain',        x.domain,
           'keep',          x.keep,
           'rollback_file', x.rollback_requested_file,
           'requested',     x.rebuild_requested_at IS NOT NULL,
           'scheduled',     x.nightly AND (x.last_attempt_at IS NULL OR x.last_attempt_at < x.latest_slot),
           'publishes',     x.after_publishes IS NOT NULL AND (
                                SELECT count(*) FROM wiki_page p
                                 WHERE p.domain = x.domain AND p.is_published
                                   AND p.published_html IS NOT NULL
                                   AND p.published_at > coalesce(x.last_attempt_at, '-infinity'::timestamptz)
                            ) >= x.after_publishes
       ) ORDER BY x.domain), '[]'::json)
  FROM slotted x;

COMMIT;
