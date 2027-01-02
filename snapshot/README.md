# snapshot

The wiki's offline snapshot job, **Tier 2** of the three-tier wiki (issue #39). Once a run
it packs every brand's published pages into a ZIM file that `kiwix-serve` (Tier 3) can
serve to readers while the write side is down. Nothing here writes to the database or
calls this service, so a failed run never stands in the way of an edit.

Who owns what (decided on #39, the same split as tube-bff-api's `downloader/`):

| Part | Where |
| --- | --- |
| The export, the ZIM build, the image (`snapshot/`) | this repo |
| The CronJob, the snapshots volume, the read-only database login | hugmesh-generator (`specs/cluster/manifests/wiki-bff-api/wiki-snapshot-*.yaml`, hugmesh-generator#1672) |

## One run

`run_snapshots.py` is the image's entrypoint. For each brand that has a published page (or
each brand in `WIKI_SNAPSHOT_DOMAINS`):

1. **Export.** `export.sql` reads that brand's published pages in one
   `REPEATABLE READ READ ONLY` transaction and prints JSON Lines.
2. **Skip if unchanged.** When the export's sha256 equals the `export_sha256` in the
   brand's `current.json`, nothing is rebuilt.
3. **Build.** `build_zim.py` renders an HTML tree, packs it with `zimwriterfs`, checks the
   result with `zimcheck -A`, and only then moves it into place.

A brand that fails is reported and the others still run; the run then exits 1. Every brand
keeps its last good snapshot. One JSON line per brand goes to stdout
(`built`, `unchanged` or `failed`).

## Controls: what runs when (hugmesh-generator#1607)

The CronJob starts the job every ten minutes. Each run reads `plan.sql`, which says which
brands are due from their row in `wiki_snapshot_state` (wiki-bff changelog 009) and
`wiki_page`:

| Due because | Set by |
| --- | --- |
| Rebuild now was pressed (`rebuild_requested_at`) | the admin console, `POST /bff/wiki/admin/offline/rebuild` |
| the brand's nightly hour (UTC, default 03:00) passed since the job last looked | the schedule, `PUT /bff/wiki/admin/offline/schedule` |
| N publishes since the job last looked (`after_publishes`, off by default) | the schedule |
| a roll-back to a kept snapshot was asked for (`rollback_requested_file`) | `POST /bff/wiki/admin/offline/rollback` |

A brand with no row takes the defaults (nightly at 03:00 UTC, keep 3). A run with nothing
due exits after that one query. After each brand, `report.sql` writes the result back to the
brand's row: the outcome and its duration, the last good build (file, pages, attachments,
size, checksum), the last failure and its reason, the snapshot readers are served
(`current_file`) and the kept snapshots (`snapshots_json`). It clears a request only when the
request was made before the run started. The job's login may write only those columns
(column grants in hugmesh-generator's `wiki-snapshot-db-role-job.yaml`), never the schedule.

A brand is reported `unchanged`, and not rebuilt, when its export is the one any kept
snapshot was built from. So after a roll-back, readers keep the snapshot an admin chose until
something new is published.

A brand follows the **mesh's default schedule** (hugmesh-generator#1607: nightly at
`WIKI_SNAPSHOT_DEFAULT_HOUR` UTC, keep `WIKI_SNAPSHOT_KEEP`, set in HugMesh Studio) until an admin
saves its own schedule on the console, which stamps `schedule_saved_at` (changelog 011). From then
on the brand's own row decides. The BFF reads the same two defaults
(`app.wiki.offline.default-nightly-hour-utc`, `app.wiki.offline.default-keep`), so the console
shows the hour the job acts on.

Before wiki-bff has created `wiki_snapshot_state`, or when the plan cannot be read, the job
falls back to the old rule: every brand, in the run that starts in the first ten minutes of
`WIKI_SNAPSHOT_FALLBACK_HOUR` (UTC; the default hour unless set).

## The export (what goes into a snapshot)

Brand-aware and published-only:

- a page only when `is_published` is true and it has a **published copy**, and then that
  copy (`published_title`, `published_html`, stamped by the publish action, changelog 008),
  never the live `title`/`content_html`, which can hold edits made after the publish;
- an attachment only when its page is in the export and the attachment existed at that
  publish (`created_at <= published_at`);
- every row of one run belongs to one brand (`domain`), and `build_zim.py` refuses an export
  with a row for another brand, a slug that is not a wiki slug, or an attachment whose page
  is not in the export.

The stored HTML is already escaped and URL-filtered by `MarkdownRenderer`; `build_zim.py`
passes it through a second allow-list (the tags and attributes CommonMark+GFM emits, and
only `http`, `https`, `mailto` and relative links). Links to
`/bff/wiki/pages/<slug>` and `/bff/wiki/pages/<slug>/attachments/<name>` are pointed at
the copies inside the ZIM, or dropped when the target is not in the snapshot.

## Snapshot naming and the volume layout

```
<WIKI_SNAPSHOT_DIR>/
  <brand-domain>/
    <brand-domain>_wiki_<YYYYMMDDTHHMMSSZ>.zim    a snapshot (UTC build time)
    <brand-domain>_wiki_<YYYYMMDDTHHMMSSZ>.json   its manifest
    current.zim  -> the newest snapshot that passed zimcheck
    current.json -> its manifest
```

The manifest holds `domain`, `file`, `built_at`, `pages`, `attachments`,
`latest_published_at`, `size_bytes`, `sha256`, `export_sha256` and `zimcheck`. A new snapshot
is written as a hidden `.partial` file, renamed into place after `zimcheck` passes, and the
two links are replaced atomically, so a reader never sees a half-written file. The newest
`WIKI_SNAPSHOT_KEEP` snapshots are kept; older ones are removed, never the current one.

**Size cap.** With `WIKI_SNAPSHOT_MAX_BYTES` set, a new snapshot that would take the whole
volume (every brand's files, less the older snapshots the new one pushes out of the kept set)
past that size is refused after `zimcheck` and before it replaces anything: the partial file is
removed, the last good snapshot stays served, and the reason lands on the console.

## Settings

| Variable | Meaning |
| --- | --- |
| `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD` or `PGPASSFILE`, `PGSSLMODE`, `PGSSLROOTCERT` | the read-only login, read by `psql` |
| `WIKI_SNAPSHOT_DIR` | the snapshots volume, default `/snapshots` |
| `WIKI_SNAPSHOT_DOMAINS` | comma-separated brands to build now whatever the plan says (a manual run); default: the plan |
| `WIKI_SNAPSHOT_KEEP` | the mesh's default: snapshots kept per brand whose admin has saved no schedule (1 to 10), default 3 |
| `WIKI_SNAPSHOT_DEFAULT_HOUR` | the mesh's default nightly hour, UTC (0 to 23), default 3 |
| `WIKI_SNAPSHOT_FALLBACK_HOUR` | the UTC hour of the no-plan fallback run, default the default hour |
| `WIKI_SNAPSHOT_MAX_BYTES` | the snapshots volume's size cap in bytes; 0 or unset = none |
| `WIKI_SNAPSHOT_LANGUAGE` | ISO 639-3 language of the pages, default `eng` |
| `WIKI_SNAPSHOT_WORK_DIR` | scratch space for the export and the HTML tree, default the temp dir |

The login needs `SELECT` on `wiki_page` and `wiki_attachment`, and `SELECT` plus column
`INSERT`/`UPDATE` on the job's own columns of `wiki_snapshot_state`.

## Known limits

- A brand whose last published page is deleted drops out of the run, and its old snapshot
  stays on the volume until someone removes that brand's directory.
- `kiwix-serve` has no sign-in, and wiki reads are role-gated with bans on top. A snapshot
  must only be served behind the same gated route as the live wiki; bans do not reach an
  offline copy someone already has.

## Tests

Standard library only, plus zim-tools (`zimwriterfs`, `zimcheck`, `zimdump`) for the build
tests and a Postgres server (`initdb`, `pg_ctl`) for the export tests; each part skips
without its tools. `fixtures/store.sql` is the test store: two brands, a draft, a page edited
after its publish, and attachments uploaded before and after a publish.

```
cd snapshot && python3 -I -m unittest discover -s tests -v
```
