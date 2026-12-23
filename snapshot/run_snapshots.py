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
shows as failed, while every brand keeps its last good snapshot. Nothing here writes to the
database or calls the wiki BFF, so a failed run never stands in the way of an edit.

Settings (environment):
  PGHOST, PGPORT, PGDATABASE, PGUSER, PGPASSWORD or PGPASSFILE, PGSSLMODE, PGSSLROOTCERT
                            the usual libpq variables, read by psql
  WIKI_SNAPSHOT_DIR         snapshots volume (default /snapshots)
  WIKI_SNAPSHOT_DOMAINS     comma-separated brands; default: every brand with a published page
  WIKI_SNAPSHOT_KEEP        snapshots kept per brand (default 3)
  WIKI_SNAPSHOT_LANGUAGE    ISO 639-3 language of the pages (default eng)
  WIKI_SNAPSHOT_WORK_DIR    scratch space for the export and the HTML tree (default: temp dir)
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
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
PSQL = ["psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1"]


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


def run(env=os.environ, psql=PSQL, zimwriterfs="zimwriterfs", zimcheck="zimcheck") -> int:
    snapshots = Path(env.get("WIKI_SNAPSHOT_DIR", "/snapshots"))
    keep = int(env.get("WIKI_SNAPSHOT_KEEP", "3"))
    language = env.get("WIKI_SNAPSHOT_LANGUAGE", "eng")
    work_root = env.get("WIKI_SNAPSHOT_WORK_DIR") or None
    listed = [d.strip() for d in env.get("WIKI_SNAPSHOT_DOMAINS", "").split(",") if d.strip()]
    try:
        domains = listed or discover(psql)
    except (subprocess.SubprocessError, OSError) as exc:
        print(json.dumps({"result": "failed", "step": "discover", "error": type(exc).__name__}), flush=True)
        return 1

    failed = 0
    for domain in domains:
        report = {"domain": domain}
        try:
            if not build_zim.DOMAIN_RE.match(domain):
                raise build_zim.ExportError(f"domain {domain!r} is not a brand domain")
            with tempfile.TemporaryDirectory(prefix="wiki-export-", dir=work_root) as work:
                src = Path(work) / "export.jsonl"
                sha = export(domain, src, psql)
                if sha == current_export_sha(snapshots, domain):
                    report["result"] = "unchanged"
                else:
                    args = argparse.Namespace(
                        domain=domain, input=str(src), snapshots_dir=str(snapshots), work_dir=work,
                        title=None, language=language, publisher="HugMesh", keep=keep, stamp=None,
                        allow_empty=False, timeout=1800, zimwriterfs=zimwriterfs, zimcheck=zimcheck,
                        export_sha256=sha)
                    manifest = build_zim.build(args)
                    report.update(result="built", file=manifest["file"], pages=manifest["pages"],
                                  attachments=manifest["attachments"], pruned=manifest["pruned"])
        except build_zim.ExportError as exc:
            failed += 1
            report.update(result="failed", error=str(exc))
        except subprocess.CalledProcessError as exc:
            failed += 1
            report.update(result="failed", error=f"{Path(str(exc.cmd[0])).name} exited {exc.returncode}")
        except (subprocess.SubprocessError, OSError) as exc:
            failed += 1
            report.update(result="failed", error=type(exc).__name__)
        print(json.dumps(report, sort_keys=True), flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(run())
