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
-- wiki_snapshot_state (changelog 009) holds the settings. A brand whose schedule no admin has
-- saved (schedule_saved_at, changelog 011, is null; or no row at all) takes the MESH'S
-- defaults, set in the Studio and passed by run_snapshots.py as the two variables below:
-- nightly at :default_hour UTC, keep :default_keep, no publish trigger. The nightly slot rule
-- is the same as WikiOfflineService.nextScheduled, which the admin console shows, and the BFF
-- reads the same two defaults (app.wiki.offline.default-*).
--
-- Variables (both always passed): default_hour 0..23, default_keep 1..10.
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
), chosen AS (
    SELECT b.domain,
           (st.schedule_saved_at IS NOT NULL) AS saved,
           st.nightly, st.nightly_hour_utc, st.after_publishes, st.keep_snapshots,
           st.rebuild_requested_at, st.rollback_requested_file, st.last_attempt_at
      FROM brands b
      LEFT JOIN wiki_snapshot_state st ON st.domain = b.domain
), settings AS (
    SELECT c.domain,
           CASE WHEN c.saved THEN c.nightly ELSE true END                           AS nightly,
           CASE WHEN c.saved THEN c.nightly_hour_utc ELSE :default_hour::int END    AS hour_utc,
           CASE WHEN c.saved THEN c.after_publishes END                             AS after_publishes,
           CASE WHEN c.saved THEN c.keep_snapshots ELSE :default_keep::int END      AS keep,
           c.rebuild_requested_at,
           c.rollback_requested_file,
           c.last_attempt_at
      FROM chosen c
), dated AS (
    SELECT s.*,
           date_trunc('day', now() AT TIME ZONE 'UTC') + make_interval(hours => s.hour_utc) AS today_slot_utc
      FROM settings s
), slotted AS (
    SELECT s.*,
           (CASE WHEN s.today_slot_utc > (now() AT TIME ZONE 'UTC')
                 THEN s.today_slot_utc - interval '1 day'
                 ELSE s.today_slot_utc END) AT TIME ZONE 'UTC' AS latest_slot
      FROM dated s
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
