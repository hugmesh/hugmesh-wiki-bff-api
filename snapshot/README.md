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

## Settings

| Variable | Meaning |
| --- | --- |
| `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD` or `PGPASSFILE`, `PGSSLMODE`, `PGSSLROOTCERT` | the read-only login, read by `psql` |
| `WIKI_SNAPSHOT_DIR` | the snapshots volume, default `/snapshots` |
| `WIKI_SNAPSHOT_DOMAINS` | comma-separated brands; default every brand with a published page |
| `WIKI_SNAPSHOT_KEEP` | snapshots kept per brand, default 3 |
| `WIKI_SNAPSHOT_LANGUAGE` | ISO 639-3 language of the pages, default `eng` |
| `WIKI_SNAPSHOT_WORK_DIR` | scratch space for the export and the HTML tree, default the temp dir |

The login needs only `SELECT` on `wiki_page` and `wiki_attachment`.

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
