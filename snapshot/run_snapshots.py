#!/usr/bin/env python3
"""One run of the wiki snapshot job: an offline ZIM for every brand with published pages.

This is the image's entrypoint (hugmesh-wiki-bff-api #39). hugmesh-generator's CronJob runs
it with a read-only database login and a snapshots volume. For each brand it:

  1. exports that brand's published pages with export.sql (psql, one read-only
     transaction);
  2. skips the brand when the export is byte-for-byte the one its current snapshot was
     built from, so an unchanged wiki is not rebuilt every night;
  3. otherwise builds, checks and swaps in a new snapshot with build_zim.build.

A brand that fails is reported and the others still run; the run then exits 1, so the Job
shows as failed, while every brand keeps its last good snapshot.

WHAT TO DO THIS RUN (hugmesh-generator#1607). The CronJob starts this every few minutes.
plan.sql reads each brand's settings and requests from wiki_snapshot_state (written by the
wiki BFF for the admin console) and says which brands are due: Rebuild now was pressed, the
nightly slot has passed, or "rebuild after N publishes" has been reached. Only those are
looked at. A roll-back request points current.zim at a kept snapshot instead. After each
brand, report.sql writes the result back to that brand's row (its own columns only), and
clears the requests it acted on.

A brand is also skipped (reported "unchanged") when its export is byte-for-byte one that a
kept snapshot was built from, so a rolled-back brand keeps serving the snapshot an admin chose
until something new is published.

Before the wiki BFF has created wiki_snapshot_state (an older BFF), or when the plan cannot
be read, the run falls back to the old rule: every brand, once a night, in the run that starts
in the first ten minutes of the fallback hour (the mesh's default hour unless set apart). Reporting is best effort: a report that fails is printed and the
build stands. Nothing here writes to wiki_page or wiki_attachment or calls the wiki BFF, so a
failed run never stands in the way of an edit.

Settings (environment):
  PGHOST, PGPORT, PGDATABASE, PGUSER, PGPASSWORD or PGPASSFILE, PGSSLMODE, PGSSLROOTCERT
                            the usual libpq variables, read by psql
  WIKI_SNAPSHOT_DIR         snapshots volume (default /snapshots)
  WIKI_SNAPSHOT_DOMAINS     comma-separated brands to build now, whatever the plan says (for a
                            manual run); default: the plan
  WIKI_SNAPSHOT_KEEP        the mesh's default: snapshots kept per brand whose admin has not
                            saved a schedule, and when there is no plan (1..10, default 3)
  WIKI_SNAPSHOT_DEFAULT_HOUR  the mesh's default nightly hour (UTC, 0..23, default 3) for a brand
                            whose admin has not saved a schedule
  WIKI_SNAPSHOT_FALLBACK_HOUR  the UTC hour of the fallback nightly run (default: the default hour)
  WIKI_SNAPSHOT_MAX_BYTES   the snapshots volume's size cap: a new snapshot that would take the
                            volume past it is refused and the last good one stays served
                            (0 or empty = no cap)
  WIKI_SNAPSHOT_LANGUAGE    ISO 639-3 language of the pages (default eng)
  WIKI_SNAPSHOT_WORK_DIR    scratch space for the export and the HTML tree (default: temp dir)
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import build_zim  # noqa: E402

DISCOVER_SQL = (
    "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY; "
    "SET LOCAL statement_timeout = '60s'; "
    "SELECT DISTINCT domain FROM wiki_page WHERE is_published AND published_html IS NOT NULL ORDER BY 1; "
    "COMMIT;"
)
STATE_PROBE_SQL = "SELECT to_regclass('public.wiki_snapshot_state') IS NOT NULL;"
PSQL = ["psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1"]
# wiki_snapshot_state.last_failure_reason is varchar(500).
MAX_REASON = 480
# The snapshot list the console shows (snapshots_json, varchar(16384)) never needs more than
# keep_snapshots (at most 10) entries; this bounds it whatever is on the volume.
MAX_LISTED = 20


def _utc_now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def _iso(when: dt.datetime) -> str:
    return when.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _stamp_to_iso(stamp: str | None) -> str | None:
    if not stamp or not build_zim.STAMP_RE.match(stamp):
        return None
    return dt.datetime.strptime(stamp, "%Y%m%dT%H%M%SZ").strftime("%Y-%m-%dT%H:%M:%SZ")


def discover(psql=PSQL) -> list[str]:
    out = subprocess.run(psql + ["-c", DISCOVER_SQL], check=True, capture_output=True, text=True, timeout=120).stdout
    return [line.strip() for line in out.splitlines() if line.strip()]


def export(domain: str, dest: Path, psql=PSQL) -> str:
    """Write the brand's export to `dest` and return its sha256."""
    with dest.open("wb") as f:
        subprocess.run(psql + ["-v", f"domain={domain}", "-f", str(HERE / "export.sql")],
                       check=True, stdout=f, stderr=subprocess.PIPE, timeout=900)
    return build_zim._sha256(dest)


def current_export_sha(snapshots: Path, domain: str) -> str | None:
    try:
        return json.loads((snapshots / domain / "current.json").read_text(encoding="utf-8")).get("export_sha256")
    except (OSError, ValueError):
        return None


def _manifests(brand_dir: Path) -> list[dict]:
    """The manifests of the kept snapshots, newest first (by the stamp in the name)."""
    out = []
    try:
        names = sorted((p.name for p in brand_dir.iterdir() if build_zim.SNAPSHOT_RE.match(p.name)), reverse=True)
    except OSError:
        return out
    for name in names:
        try:
            m = json.loads((brand_dir / name).with_suffix(".json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            m = {}
        m["file"] = name
        out.append(m)
    return out


def kept_export_shas(snapshots: Path, domain: str) -> set[str]:
    """Export checksums that a kept snapshot of this brand was built from."""
    shas = {m.get("export_sha256") for m in _manifests(snapshots / domain)}
    current = current_export_sha(snapshots, domain)
    return {sha for sha in shas | {current} if sha}


def current_file(snapshots: Path, domain: str) -> str | None:
    link = snapshots / domain / "current.zim"
    return os.readlink(link) if link.is_symlink() else None


def snapshot_list(snapshots: Path, domain: str) -> str:
    """The kept snapshots as the console lists them: a JSON array, newest first."""
    rows = []
    for m in _manifests(snapshots / domain)[:MAX_LISTED]:
        rows.append({
            "file": m["file"],
            "built_at": _stamp_to_iso(m.get("built_at")),
            "pages": m.get("pages") if isinstance(m.get("pages"), int) else None,
            "size_bytes": m.get("size_bytes") if isinstance(m.get("size_bytes"), int) else None,
        })
    return json.dumps(rows, sort_keys=True, separators=(",", ":"))


def rollback(snapshots: Path, domain: str, file: str) -> None:
    """Serve a kept snapshot again: point current.zim and current.json at it."""
    match = build_zim.SNAPSHOT_RE.match(file or "")
    if not match or match.group("domain") != domain or "/" in file:
        raise build_zim.ExportError(f"{file!r} is not a snapshot of {domain}")
    brand_dir = snapshots / domain
    target = brand_dir / file
    manifest = target.with_suffix(".json")
    if not target.is_file() or target.is_symlink() or not manifest.is_file():
        raise build_zim.ExportError(f"{file} is no longer on the volume")
    build_zim._relink(target.name, brand_dir / "current.zim")
    build_zim._relink(manifest.name, brand_dir / "current.json")


def has_state_table(psql=PSQL) -> bool:
    out = subprocess.run(psql + ["-c", STATE_PROBE_SQL], check=True, capture_output=True, text=True, timeout=60).stdout
    return out.strip() == "t"


def _bounded(env, name: str, default: int, low: int, high: int) -> int:
    """An integer setting from the environment, or ``default`` when it is unset, not a number
    or out of ``low..high`` (printed, so a bad value in the Studio or a manifest is seen)."""
    raw = str(env.get(name, "") or "").strip()
    if not raw:
        return default
    try:
        value = int(raw)
    except ValueError:
        value = None
    if value is None or not low <= value <= high:
        print(json.dumps({"result": "setting_ignored", "name": name, "allowed": f"{low}..{high}"}), flush=True)
        return default
    return value


def mesh_defaults(env) -> dict:
    """The mesh's schedule defaults and size cap (set in the Studio, hugmesh-generator#1607)."""
    hour = _bounded(env, "WIKI_SNAPSHOT_DEFAULT_HOUR", 3, 0, 23)
    return {
        "hour": hour,
        "keep": _bounded(env, "WIKI_SNAPSHOT_KEEP", 3, 1, 10),
        "fallback_hour": _bounded(env, "WIKI_SNAPSHOT_FALLBACK_HOUR", hour, 0, 23),
        "max_bytes": _bounded(env, "WIKI_SNAPSHOT_MAX_BYTES", 0, 0, 1 << 50),
    }


def read_plan(psql=PSQL, default_hour: int = 3, default_keep: int = 3) -> list[dict]:
    out = subprocess.run(psql + ["-v", f"default_hour={int(default_hour)}", "-v", f"default_keep={int(default_keep)}",
                                 "-f", str(HERE / "plan.sql")], check=True, capture_output=True, text=True,
                         timeout=120).stdout
    lines = [line for line in out.splitlines() if line.strip()]
    plan = json.loads(lines[-1]) if lines else []
    if not isinstance(plan, list):
        raise ValueError("the plan is not a list")
    return [p for p in plan if isinstance(p, dict) and isinstance(p.get("domain"), str)]


def fallback_due(now: dt.datetime, hour: int) -> bool:
    """The old nightly rule, for a run with no plan: only the run that starts in that hour's
    first ten minutes (the CronJob starts one every ten minutes)."""
    return now.hour == hour and now.minute < 10


def report(entry: dict, psql=PSQL) -> None:
    """Write one brand's result to wiki_snapshot_state. Every variable is always passed."""
    names = ("domain", "started_at", "outcome", "duration_ms", "built_at", "file", "pages", "attachments",
             "size_bytes", "sha256", "error", "current_file", "snapshots_json", "rollback_done")
    args = []
    for name in names:
        value = entry.get(name)
        args += ["-v", f"{name}={'' if value is None else value}"]
    subprocess.run(psql + args + ["-f", str(HERE / "report.sql")], check=True, capture_output=True, text=True,
                   timeout=60)


def plan_for(env, psql, now) -> tuple[list[dict], bool]:
    """The brands to look at this run, and whether results can be reported."""
    defaults = mesh_defaults(env)
    listed = [d.strip() for d in env.get("WIKI_SNAPSHOT_DOMAINS", "").split(",") if d.strip()]
    try:
        stateful = has_state_table(psql)
    except (subprocess.SubprocessError, OSError):
        stateful = False
    if listed:
        return [{"domain": d, "requested": True} for d in listed], stateful
    if stateful:
        try:
            return [p for p in read_plan(psql, defaults["hour"], defaults["keep"])
                    if p.get("requested") or p.get("scheduled") or p.get("publishes") or p.get("rollback_file")], True
        except (subprocess.SubprocessError, OSError, ValueError) as exc:
            print(json.dumps({"result": "fallback", "step": "plan", "error": type(exc).__name__}), flush=True)
    if not fallback_due(now, defaults["fallback_hour"]):
        return [], False
    return [{"domain": d, "scheduled": True} for d in discover(psql)], False


def run(env=os.environ, psql=PSQL, zimwriterfs="zimwriterfs", zimcheck="zimcheck", now=None) -> int:
    snapshots = Path(env.get("WIKI_SNAPSHOT_DIR", "/snapshots"))
    defaults = mesh_defaults(env)
    default_keep = defaults["keep"]
    language = env.get("WIKI_SNAPSHOT_LANGUAGE", "eng")
    work_root = env.get("WIKI_SNAPSHOT_WORK_DIR") or None
    try:
        plan, stateful = plan_for(env, psql, now or _utc_now())
    except (subprocess.SubprocessError, OSError) as exc:
        print(json.dumps({"result": "failed", "step": "discover", "error": type(exc).__name__}), flush=True)
        return 1

    failed = 0
    for item in plan:
        domain = item["domain"]
        started = _utc_now()
        clock = time.monotonic()
        result = {"domain": domain}
        entry = {"domain": domain, "started_at": _iso(started)}
        keep = item.get("keep") if isinstance(item.get("keep"), int) and 1 <= item.get("keep") <= 10 else default_keep
        try:
            if not build_zim.DOMAIN_RE.match(domain):
                raise build_zim.ExportError(f"domain {domain!r} is not a brand domain")
            if item.get("rollback_file"):
                entry["rollback_done"] = "1"
                rollback(snapshots, domain, item["rollback_file"])
                result.update(result="rolled_back", file=item["rollback_file"])
            else:
                with tempfile.TemporaryDirectory(prefix="wiki-export-", dir=work_root) as work:
                    src = Path(work) / "export.jsonl"
                    sha = export(domain, src, psql)
                    if sha in kept_export_shas(snapshots, domain):
                        result["result"] = "unchanged"
                    else:
                        args = argparse.Namespace(
                            domain=domain, input=str(src), snapshots_dir=str(snapshots), work_dir=work,
                            title=None, language=language, publisher="HugMesh", keep=keep, stamp=None,
                            allow_empty=False, timeout=1800, zimwriterfs=zimwriterfs, zimcheck=zimcheck,
                            export_sha256=sha, max_bytes=defaults["max_bytes"])
                        manifest = build_zim.build(args)
                        result.update(result="built", file=manifest["file"], pages=manifest["pages"],
                                      attachments=manifest["attachments"], pruned=manifest["pruned"])
                        entry.update(built_at=_stamp_to_iso(manifest["built_at"]), file=manifest["file"],
                                     pages=manifest["pages"], attachments=manifest["attachments"],
                                     size_bytes=manifest["size_bytes"], sha256=manifest["sha256"])
                if result["result"] == "unchanged" and keep < len(_manifests(snapshots / domain)):
                    result["pruned"] = build_zim.prune(snapshots / domain, keep)
        except build_zim.ExportError as exc:
            failed += 1
            result.update(result="failed", error=str(exc))
        except subprocess.CalledProcessError as exc:
            failed += 1
            result.update(result="failed", error=f"{Path(str(exc.cmd[0])).name} exited {exc.returncode}")
        except (subprocess.SubprocessError, OSError) as exc:
            failed += 1
            result.update(result="failed", error=type(exc).__name__)
        if stateful:
            entry.update(outcome=result["result"], duration_ms=int((time.monotonic() - clock) * 1000),
                         error=(result.get("error") or "")[:MAX_REASON] or None,
                         current_file=current_file(snapshots, domain),
                         snapshots_json=snapshot_list(snapshots, domain))
            try:
                report(entry, psql)
            except (subprocess.SubprocessError, OSError) as exc:
                result["report"] = f"failed: {type(exc).__name__}"
        print(json.dumps(result, sort_keys=True), flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(run())
