"""Tests for the wiki snapshot job (wiki-bff #39): export.sql, build_zim.py, run_snapshots.py.

The build tests need zim-tools (zimwriterfs, zimcheck, zimdump) on PATH. The export test
also needs a Postgres server binary (initdb, pg_ctl); it is skipped when there is none.
Run:  python3 -m unittest discover -s tests -v
"""

import contextlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(HERE))
import build_zim  # noqa: E402
import run_snapshots  # noqa: E402

import datetime as dt  # noqa: E402

FALLBACK_NOW = dt.datetime(2026, 12, 30, 3, 4, tzinfo=dt.timezone.utc)

HAVE_ZIM = all(shutil.which(t) for t in ("zimwriterfs", "zimcheck", "zimdump"))
# CI sets this so a missing tool fails the run instead of quietly skipping the tests.
REQUIRE_TOOLS = os.environ.get("WIKI_SNAPSHOT_REQUIRE_TOOLS") == "1"
if REQUIRE_TOOLS and not HAVE_ZIM:
    raise RuntimeError("WIKI_SNAPSHOT_REQUIRE_TOOLS=1 but zimwriterfs, zimcheck or zimdump is missing")


def _pg_bindir():
    for cand in sorted(Path("/usr/lib/postgresql").glob("*/bin"), reverse=True):
        if (cand / "initdb").exists():
            return cand
    found = shutil.which("initdb")
    return Path(found).parent if found else None


def _row(**kw):
    base = {"kind": "page", "domain": "mesh.example", "slug": "a", "title": "A", "html": "<p>a</p>",
            "published_at": "2026-12-01T10:00:00Z"}
    base.update(kw)
    return json.dumps(base)


def _zim_entries(zim):
    out = subprocess.run(["zimdump", "list", str(zim)], check=True, capture_output=True, text=True).stdout
    return {line.strip() for line in out.splitlines() if line.strip()}


def _zim_read(zim, path):
    return subprocess.run(["zimdump", "show", f"--url={path}", str(zim)], check=True,
                          capture_output=True).stdout.decode("utf-8", "replace")


class ExportTest(unittest.TestCase):
    """export.sql against a throwaway Postgres loaded with fixtures/store.sql."""

    @classmethod
    def setUpClass(cls):
        cls.bindir = _pg_bindir()
        if cls.bindir is None:
            if REQUIRE_TOOLS:
                raise RuntimeError("WIKI_SNAPSHOT_REQUIRE_TOOLS=1 but no Postgres server binaries")
            raise unittest.SkipTest("no Postgres server binaries")
        cls.tmp = tempfile.mkdtemp(prefix="wiki-zim-pg-")
        os.chmod(cls.tmp, 0o777)
        cls.data = Path(cls.tmp) / "data"
        cls.sock = Path(cls.tmp)
        cls.as_user = [] if os.geteuid() != 0 else ["runuser", "-u", "postgres", "--"]
        subprocess.run(cls.as_user + [str(cls.bindir / "initdb"), "-A", "trust", "-U", "postgres", "-D", str(cls.data)],
                       check=True, capture_output=True)
        subprocess.run(cls.as_user + [str(cls.bindir / "pg_ctl"), "-D", str(cls.data), "-w", "-l", str(Path(cls.tmp) / "log"),
                        "-o", f"-c listen_addresses='' -c unix_socket_directories={cls.sock}", "start"],
                       check=True, capture_output=True)
        cls.psql = ["psql", "-X", "-q", "-h", str(cls.sock), "-U", "postgres", "-d", "postgres", "-v", "ON_ERROR_STOP=1"]
        subprocess.run(cls.psql + ["-f", str(HERE / "fixtures" / "store.sql")], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        subprocess.run(cls.as_user + [str(cls.bindir / "pg_ctl"), "-D", str(cls.data), "-m", "fast", "stop"],
                       capture_output=True)
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def export(self, domain):
        out = subprocess.run(self.psql + ["-A", "-t", "-v", f"domain={domain}", "-f", str(HERE / "export.sql")],
                             check=True, capture_output=True, text=True).stdout
        return [json.loads(line) for line in out.splitlines() if line.strip()]

    def test_only_published_copies_of_one_brand(self):
        rows = self.export("mesh.example")
        pages = {r["slug"]: r for r in rows if r["kind"] == "page"}
        self.assertEqual(set(pages), {"getting-started", "house-rules"})
        self.assertEqual(pages["house-rules"]["title"], "House rules")
        text = json.dumps(rows)
        for leaked in ("UNPUBLISHED-EDIT", "DRAFT-ONLY", "OTHER-BRAND", "draft rename"):
            self.assertNotIn(leaked, text)
        self.assertEqual({r["domain"] for r in rows}, {"mesh.example"})

    def test_attachments_only_from_before_the_publish(self):
        rows = self.export("mesh.example")
        names = {(r["slug"], r["filename"]) for r in rows if r["kind"] == "attachment"}
        self.assertIn(("getting-started", "map.png"), names)
        self.assertNotIn(("getting-started", "later.txt"), names)
        self.assertNotIn(("draft-page", "draft.txt"), names)

    def test_export_feeds_a_valid_zim(self):
        if not HAVE_ZIM:
            self.skipTest("zim-tools not installed")
        rows = self.export("mesh.example")
        with tempfile.TemporaryDirectory() as snaps:
            src = Path(snaps) / "export.jsonl"
            src.write_text("\n".join(json.dumps(r) for r in rows) + "\n")
            rc = build_zim.main(["--domain", "mesh.example", "--input", str(src), "--snapshots-dir", snaps,
                                 "--stamp", "20261223T120000Z"])
            self.assertEqual(rc, 0)
            zim = Path(snaps) / "mesh.example" / "current.zim"
            entries = _zim_entries(zim)
            self.assertIn("pages/house-rules.html", entries)
            self.assertIn("attachments/getting-started/map.png", entries)
            self.assertIn("attachments/house-rules/passwd", entries)   # traversal name flattened
            rules = _zim_read(zim, "pages/house-rules.html")
            self.assertIn("Be kind.", rules)
            self.assertNotIn("<script", rules)
            self.assertNotIn("javascript:", rules)
            self.assertIn('href="https://example.org/"', rules)
            start = _zim_read(zim, "pages/getting-started.html")
            self.assertIn('href="house-rules.html"', start)
            self.assertIn('src="../attachments/getting-started/map.png"', start)


    # ── run_snapshots.py: the job's entrypoint, against the same store ──────────

    def run_job(self, snaps, **env):
        base = {"WIKI_SNAPSHOT_DIR": str(snaps)}
        base.update(env)
        # This store has no wiki_snapshot_state (an older wiki BFF), so the job falls back to
        # one run a night; pin the clock inside that run's ten minutes.
        return run_snapshots.run(base, psql=["psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1",
                                             "-h", str(self.sock), "-U", "postgres", "-d", "postgres"],
                                 now=FALLBACK_NOW)

    def test_job_finds_every_brand_with_published_pages(self):
        psql = ["psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-h", str(self.sock), "-U", "postgres", "-d", "postgres"]
        self.assertEqual(run_snapshots.discover(psql), ["mesh.example", "other.example"])

    def test_job_builds_each_brand_then_skips_an_unchanged_one(self):
        if not HAVE_ZIM:
            self.skipTest("zim-tools not installed")
        with tempfile.TemporaryDirectory() as snaps:
            self.assertEqual(self.run_job(snaps), 0)
            first = {d: os.readlink(Path(snaps) / d / "current.zim") for d in ("mesh.example", "other.example")}
            other = _zim_read(Path(snaps) / "other.example" / "current.zim", "pages/getting-started.html")
            self.assertIn("OTHER-BRAND", other)
            mesh = Path(snaps) / "mesh.example" / "current.zim"
            self.assertNotIn("pages/draft-page.html", _zim_entries(mesh))
            time.sleep(1.1)   # a rebuild would get a new stamp
            self.assertEqual(self.run_job(snaps), 0)
            again = {d: os.readlink(Path(snaps) / d / "current.zim") for d in first}
            self.assertEqual(again, first)
            self.assertEqual(len(list((Path(snaps) / "mesh.example").glob("*_wiki_*.zim"))), 1)

    def test_one_failing_brand_does_not_stop_the_others(self):
        if not HAVE_ZIM:
            self.skipTest("zim-tools not installed")
        with tempfile.TemporaryDirectory() as snaps:
            rc = self.run_job(snaps, WIKI_SNAPSHOT_DOMAINS="Not_A_Domain,nothing-published.example,mesh.example")
            self.assertEqual(rc, 1)
            self.assertTrue((Path(snaps) / "mesh.example" / "current.zim").exists())
            self.assertFalse((Path(snaps) / "nothing-published.example" / "current.zim").exists())
            self.assertFalse((Path(snaps) / "Not_A_Domain").exists())


@unittest.skipUnless(HAVE_ZIM, "zim-tools not installed")
class BuildTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="wiki-zim-"))
        self.snaps = self.tmp / "snapshots"
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def run_build(self, rows, stamp, *extra):
        src = self.tmp / f"{stamp}.jsonl"
        src.write_text("\n".join(rows) + "\n")
        return build_zim.main(["--domain", "mesh.example", "--input", str(src), "--snapshots-dir", str(self.snaps),
                               "--stamp", stamp, *extra])

    def brand(self):
        return self.snaps / "mesh.example"

    def test_writes_snapshot_manifest_and_links(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z"), 0)
        manifest = json.loads((self.brand() / "current.json").read_text())
        self.assertEqual(manifest["file"], "mesh.example_wiki_20261223T120000Z.zim")
        self.assertEqual(manifest["pages"], 1)
        self.assertEqual(manifest["zimcheck"], "passed")
        self.assertEqual(os.readlink(self.brand() / "current.zim"), manifest["file"])
        self.assertEqual(build_zim._sha256(self.brand() / manifest["file"]), manifest["sha256"])
        subprocess.run(["zimcheck", "-A", str(self.brand() / "current.zim")], check=True, capture_output=True)

    def test_foreign_brand_row_is_refused_and_nothing_changes(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z"), 0)
        before = os.readlink(self.brand() / "current.zim")
        self.assertEqual(self.run_build([_row(), _row(slug="b", domain="other.example")], "20261223T130000Z"), 2)
        self.assertEqual(os.readlink(self.brand() / "current.zim"), before)
        self.assertFalse(list(self.brand().glob("*20261223T130000Z*")))

    def test_failed_zimwriterfs_keeps_the_last_good_snapshot(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z"), 0)
        before = os.readlink(self.brand() / "current.zim")
        fake = self.tmp / "zimwriterfs"
        fake.write_text("#!/bin/sh\necho half > \"$(eval echo \\${$#})\"\nexit 1\n")
        fake.chmod(0o755)
        self.assertEqual(self.run_build([_row()], "20261223T130000Z", "--zimwriterfs", str(fake)), 3)
        self.assertEqual(os.readlink(self.brand() / "current.zim"), before)
        self.assertEqual(sorted(p.name for p in self.brand().iterdir() if p.name.startswith(".")), [])

    def test_failed_zimcheck_keeps_the_last_good_snapshot(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z"), 0)
        before = os.readlink(self.brand() / "current.zim")
        fake = self.tmp / "zimcheck"
        fake.write_text("#!/bin/sh\nexit 1\n")
        fake.chmod(0o755)
        self.assertEqual(self.run_build([_row()], "20261223T130000Z", "--zimcheck", str(fake)), 3)
        self.assertEqual(os.readlink(self.brand() / "current.zim"), before)
        self.assertFalse(list(self.brand().glob("*20261223T130000Z*")))

    def test_empty_export_is_refused_unless_asked(self):
        self.assertEqual(self.run_build([], "20261223T120000Z"), 2)
        self.assertEqual(self.run_build([], "20261223T120000Z", "--allow-empty"), 0)

    def test_bad_slug_and_orphan_attachment_are_refused(self):
        self.assertEqual(self.run_build([_row(slug="../x")], "20261223T120000Z"), 2)
        orphan = json.dumps({"kind": "attachment", "domain": "mesh.example", "slug": "nope", "filename": "f",
                             "mime_type": "text/plain", "data_b64": "eA=="})
        self.assertEqual(self.run_build([_row(), orphan], "20261223T120000Z"), 2)

    def test_keeps_only_the_newest_snapshots(self):
        for hour in range(10, 15):
            self.assertEqual(self.run_build([_row()], f"20261223T{hour}0000Z", "--keep", "2"), 0)
        left = sorted(p.name for p in self.brand().glob("*.zim") if not p.is_symlink())
        self.assertEqual(left, ["mesh.example_wiki_20261223T130000Z.zim", "mesh.example_wiki_20261223T140000Z.zim"])
        self.assertEqual(os.readlink(self.brand() / "current.zim"), left[-1])


    def test_size_cap_refuses_a_snapshot_that_would_fill_the_volume(self):
        # hugmesh-generator#1607: the mesh's cap, set in the Studio, is on the whole volume.
        self.assertEqual(self.run_build([_row()], "20261223T120000Z"), 0)
        before = os.readlink(self.brand() / "current.zim")
        cap = build_zim.volume_bytes(self.snaps) + 1024          # less than a second snapshot
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            code = self.run_build([_row()], "20261223T130000Z", "--max-bytes", str(cap))
        self.assertEqual(code, 2)
        self.assertIn("cap", err.getvalue())
        self.assertIn("last good snapshot is still served", err.getvalue())
        self.assertEqual(os.readlink(self.brand() / "current.zim"), before)
        self.assertFalse(list(self.brand().glob("*20261223T130000Z*")))
        self.assertEqual(sorted(p.name for p in self.brand().iterdir() if p.name.startswith(".")), [])
        # No cap (0), the same build goes through.
        self.assertEqual(self.run_build([_row()], "20261223T130000Z", "--max-bytes", "0"), 0)

    def test_size_cap_counts_the_space_the_kept_set_frees(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z", "--keep", "1"), 0)
        cap = build_zim.volume_bytes(self.snaps) + 8192          # room for one snapshot, not two
        self.assertEqual(self.run_build([_row()], "20261223T130000Z", "--keep", "1", "--max-bytes", str(cap)), 0)
        self.assertEqual(os.readlink(self.brand() / "current.zim"), "mesh.example_wiki_20261223T130000Z.zim")
        self.assertEqual(len([p for p in self.brand().glob("*.zim") if not p.is_symlink()]), 1)

    def test_size_cap_counts_every_brand_on_the_volume(self):
        self.assertEqual(self.run_build([_row()], "20261223T120000Z", "--keep", "1"), 0)
        cap = build_zim.volume_bytes(self.snaps) + 8192
        other = self.snaps / "other.example"
        other.mkdir()
        (other / "other.example_wiki_20261223T120000Z.zim").write_bytes(b"x" * 65536)
        (other / "current.zim").symlink_to("other.example_wiki_20261223T120000Z.zim")   # a link is not counted twice
        with contextlib.redirect_stderr(io.StringIO()):
            code = self.run_build([_row()], "20261223T130000Z", "--keep", "1", "--max-bytes", str(cap))
        self.assertEqual(code, 2)
        self.assertEqual(os.readlink(self.brand() / "current.zim"), "mesh.example_wiki_20261223T120000Z.zim")


class SanitizeTest(unittest.TestCase):
    def test_drops_unsafe_markup(self):
        out = build_zim.sanitize(
            '<p onclick="x">a<script>bad()</script><iframe src="x"></iframe>'
            '<a href="javascript:x">j</a><a href="//evil.example/">p</a><a href="#s">f</a></p>', set(), set())
        self.assertEqual(out, '<p>a<a>j</a><a>p</a><a href="#s">f</a></p>')

    def test_safe_filename(self):
        self.assertEqual(build_zim.safe_filename("../../etc/passwd"), "passwd")
        self.assertEqual(build_zim.safe_filename(".hidden"), "hidden")
        self.assertEqual(build_zim.safe_filename("a b/ü.png"), "_.png")


if __name__ == "__main__":
    unittest.main()
