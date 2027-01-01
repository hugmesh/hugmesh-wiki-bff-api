"""Tests for the snapshot job's controls (hugmesh-generator#1607): plan.sql, report.sql, and
run_snapshots.py's plan, roll-back and report steps.

The Postgres tests need a server binary (initdb, pg_ctl) and psql; the build test also needs
zim-tools. Each class is skipped without its tools, unless WIKI_SNAPSHOT_REQUIRE_TOOLS=1.
Run:  python3 -m unittest discover -s tests -v
"""

import datetime as dt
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
sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_zim  # noqa: E402
import run_snapshots  # noqa: E402
from test_build_zim import HAVE_ZIM, REQUIRE_TOOLS, _pg_bindir  # noqa: E402

UTC = dt.timezone.utc


def _write_snapshot(brand_dir: Path, domain: str, stamp: str, export_sha: str, pages: int = 1) -> str:
    """A kept snapshot as build_zim leaves it (the .zim content is not read here)."""
    brand_dir.mkdir(parents=True, exist_ok=True)
    name = f"{domain}_wiki_{stamp}.zim"
    (brand_dir / name).write_bytes(b"ZIM")
    (brand_dir / name).with_suffix(".json").write_text(json.dumps({
        "domain": domain, "file": name, "built_at": stamp, "pages": pages, "size_bytes": 3,
        "export_sha256": export_sha}))
    return name


class ControlUnitTest(unittest.TestCase):
    """The steps that need no database and no zim-tools."""

    def setUp(self):
        self.snaps = Path(tempfile.mkdtemp(prefix="wiki-ctl-"))
        self.addCleanup(shutil.rmtree, self.snaps, ignore_errors=True)
        self.brand = self.snaps / "mesh.example"
        self.old = _write_snapshot(self.brand, "mesh.example", "20261201T031700Z", "sha-old", pages=4)
        self.new = _write_snapshot(self.brand, "mesh.example", "20261202T031700Z", "sha-new", pages=5)
        build_zim._relink(self.new, self.brand / "current.zim")
        build_zim._relink(Path(self.new).with_suffix(".json").name, self.brand / "current.json")

    def test_fallback_runs_only_in_its_ten_minutes(self):
        self.assertTrue(run_snapshots.fallback_due(dt.datetime(2026, 12, 30, 3, 0, tzinfo=UTC), 3))
        self.assertTrue(run_snapshots.fallback_due(dt.datetime(2026, 12, 30, 3, 9, tzinfo=UTC), 3))
        self.assertFalse(run_snapshots.fallback_due(dt.datetime(2026, 12, 30, 3, 10, tzinfo=UTC), 3))
        self.assertFalse(run_snapshots.fallback_due(dt.datetime(2026, 12, 30, 4, 0, tzinfo=UTC), 3))

    def test_every_kept_export_counts_as_built(self):
        self.assertEqual(run_snapshots.kept_export_shas(self.snaps, "mesh.example"), {"sha-old", "sha-new"})

    def test_rollback_points_readers_at_the_kept_snapshot(self):
        run_snapshots.rollback(self.snaps, "mesh.example", self.old)
        self.assertEqual(os.readlink(self.brand / "current.zim"), self.old)
        self.assertEqual(os.readlink(self.brand / "current.json"), Path(self.old).with_suffix(".json").name)
        self.assertEqual(run_snapshots.current_file(self.snaps, "mesh.example"), self.old)

    def test_rollback_refuses_another_brand_a_path_or_a_missing_file(self):
        for bad in ("other.example_wiki_20261201T031700Z.zim", "../x_wiki_20261201T031700Z.zim",
                    "mesh.example_wiki_20261130T031700Z.zim", "current.zim"):
            with self.subTest(bad=bad):
                with self.assertRaises(build_zim.ExportError):
                    run_snapshots.rollback(self.snaps, "mesh.example", bad)
        self.assertEqual(os.readlink(self.brand / "current.zim"), self.new)

    def test_snapshot_list_is_newest_first_with_iso_times(self):
        rows = json.loads(run_snapshots.snapshot_list(self.snaps, "mesh.example"))
        self.assertEqual([r["file"] for r in rows], [self.new, self.old])
        self.assertEqual(rows[0]["built_at"], "2026-12-02T03:17:00Z")
        self.assertEqual(rows[1]["pages"], 4)

    def test_no_database_means_no_work_outside_the_fallback_slot(self):
        failing = [sys.executable, "-c", "import sys; sys.exit(2)"]
        plan, stateful = run_snapshots.plan_for({}, failing, dt.datetime(2026, 12, 30, 12, 0, tzinfo=UTC))
        self.assertEqual((plan, stateful), ([], False))

    def test_mesh_defaults_are_read_in_range_or_fall_back(self):
        self.assertEqual(run_snapshots.mesh_defaults({}), {"hour": 3, "keep": 3, "fallback_hour": 3, "max_bytes": 0})
        got = run_snapshots.mesh_defaults({"WIKI_SNAPSHOT_DEFAULT_HOUR": "22", "WIKI_SNAPSHOT_KEEP": "5",
                                           "WIKI_SNAPSHOT_MAX_BYTES": "1073741824"})
        self.assertEqual(got, {"hour": 22, "keep": 5, "fallback_hour": 22, "max_bytes": 1073741824})
        got = run_snapshots.mesh_defaults({"WIKI_SNAPSHOT_DEFAULT_HOUR": "24", "WIKI_SNAPSHOT_KEEP": "0",
                                           "WIKI_SNAPSHOT_MAX_BYTES": "lots", "WIKI_SNAPSHOT_FALLBACK_HOUR": "4"})
        self.assertEqual(got, {"hour": 3, "keep": 3, "fallback_hour": 4, "max_bytes": 0})

    def test_no_plan_falls_back_in_the_meshs_default_hour(self):
        failing = ["false"]
        plan, _ = run_snapshots.plan_for({"WIKI_SNAPSHOT_DEFAULT_HOUR": "12"}, failing,
                                         dt.datetime(2026, 12, 30, 3, 0, tzinfo=UTC))
        self.assertEqual(plan, [])

    def test_listed_domains_are_built_whatever_the_plan(self):
        failing = [sys.executable, "-c", "import sys; sys.exit(2)"]
        plan, stateful = run_snapshots.plan_for({"WIKI_SNAPSHOT_DOMAINS": "a.example, b.example"}, failing,
                                                dt.datetime(2026, 12, 30, 12, 0, tzinfo=UTC))
        self.assertEqual([p["domain"] for p in plan], ["a.example", "b.example"])
        self.assertFalse(stateful)


class ControlPgTest(unittest.TestCase):
    """plan.sql and report.sql against a throwaway Postgres with the store and the state table."""

    @classmethod
    def setUpClass(cls):
        cls.bindir = _pg_bindir()
        if cls.bindir is None:
            if REQUIRE_TOOLS:
                raise RuntimeError("WIKI_SNAPSHOT_REQUIRE_TOOLS=1 but no Postgres server binaries")
            raise unittest.SkipTest("no Postgres server binaries")
        cls.tmp = tempfile.mkdtemp(prefix="wiki-ctl-pg-")
        os.chmod(cls.tmp, 0o777)
        cls.data = Path(cls.tmp) / "data"
        cls.as_user = [] if os.geteuid() != 0 else ["runuser", "-u", "postgres", "--"]
        subprocess.run(cls.as_user + [str(cls.bindir / "initdb"), "-A", "trust", "-U", "postgres", "-D", str(cls.data)],
                       check=True, capture_output=True)
        subprocess.run(cls.as_user + [str(cls.bindir / "pg_ctl"), "-D", str(cls.data), "-w", "-l",
                                      str(Path(cls.tmp) / "log"),
                                      "-o", f"-c listen_addresses='' -c unix_socket_directories={cls.tmp}", "start"],
                       check=True, capture_output=True)
        cls.admin = ["psql", "-X", "-q", "-h", cls.tmp, "-U", "postgres", "-d", "postgres", "-v", "ON_ERROR_STOP=1"]
        cls.job = ["psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-h", cls.tmp, "-U", "postgres",
                   "-d", "postgres"]
        for fixture in ("store.sql", "state.sql"):
            subprocess.run(cls.admin + ["-f", str(HERE / "fixtures" / fixture)], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        subprocess.run(cls.as_user + [str(cls.bindir / "pg_ctl"), "-D", str(cls.data), "-m", "fast", "stop"],
                       capture_output=True)
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def setUp(self):
        self.sql("DELETE FROM wiki_snapshot_state")

    def sql(self, statement):
        return subprocess.run(self.job + ["-c", statement], check=True, capture_output=True, text=True).stdout.strip()

    def plan(self):
        return {p["domain"]: p for p in run_snapshots.read_plan(self.job)}

    def report(self, **entry):
        base = {"domain": "mesh.example", "started_at": "2030-01-01T00:00:00Z", "outcome": "unchanged"}
        base.update(entry)
        run_snapshots.report(base, self.job)

    def test_the_state_table_is_seen(self):
        self.assertTrue(run_snapshots.has_state_table(self.job))

    def test_a_brand_never_looked_at_is_due(self):
        plan = self.plan()
        self.assertEqual(sorted(plan), ["mesh.example", "other.example"])
        self.assertTrue(plan["mesh.example"]["scheduled"])
        self.assertFalse(plan["mesh.example"]["requested"])
        self.assertFalse(plan["mesh.example"]["publishes"])
        self.assertEqual(plan["mesh.example"]["keep"], 3)
        self.assertIsNone(plan["mesh.example"]["rollback_file"])

    def test_a_look_after_the_slot_is_not_due_until_the_next_slot(self):
        self.report(started_at=dt.datetime.now(UTC).strftime("%Y-%m-%dT%H:%M:%SZ"))
        self.assertFalse(self.plan()["mesh.example"]["scheduled"])
        self.assertTrue(self.plan()["other.example"]["scheduled"])

    def test_nightly_off_is_never_scheduled(self):
        self.sql("INSERT INTO wiki_snapshot_state (domain, nightly, schedule_saved_at) "
                 "VALUES ('mesh.example', false, now())")
        self.assertFalse(self.plan()["mesh.example"]["scheduled"])

    def test_a_brand_whose_schedule_no_admin_saved_takes_the_meshs_defaults(self):
        # The job's own report creates the row with the column defaults (hour 3, keep 3): those
        # are not an admin's choice, so the mesh's defaults from the Studio still apply.
        self.report(started_at="2030-01-01T00:00:00Z")
        plan = {p["domain"]: p for p in run_snapshots.read_plan(self.job, default_hour=5, default_keep=7)}
        self.assertEqual(plan["mesh.example"]["keep"], 7)
        self.assertEqual(plan["other.example"]["keep"], 7)
        # An hour that is always still to come today (or passed less than a day ago) decides
        # "scheduled": with the last look in 2030, no slot has passed since.
        self.assertFalse(plan["mesh.example"]["scheduled"])
        self.assertTrue(plan["other.example"]["scheduled"])

    def test_a_saved_schedule_wins_over_the_meshs_defaults(self):
        self.sql("INSERT INTO wiki_snapshot_state (domain, nightly, nightly_hour_utc, keep_snapshots, "
                 "after_publishes, schedule_saved_at) VALUES ('mesh.example', false, 3, 2, 1, now())")
        plan = {p["domain"]: p for p in run_snapshots.read_plan(self.job, default_hour=5, default_keep=7)}
        self.assertEqual(plan["mesh.example"]["keep"], 2)
        self.assertFalse(plan["mesh.example"]["scheduled"])      # the admin turned nightly off
        self.assertTrue(plan["mesh.example"]["publishes"])       # ... and asked for after 1 publish
        self.assertEqual(plan["other.example"]["keep"], 7)

    def test_unsaved_publish_trigger_and_nightly_off_are_not_read(self):
        # Only an admin's save sets these; a row without schedule_saved_at is the mesh default.
        self.sql("INSERT INTO wiki_snapshot_state (domain, nightly, after_publishes) "
                 "VALUES ('mesh.example', false, 1)")
        plan = self.plan()
        self.assertTrue(plan["mesh.example"]["scheduled"])
        self.assertFalse(plan["mesh.example"]["publishes"])

    def test_the_mesh_default_hour_decides_the_slot(self):
        now = dt.datetime.now(UTC)
        past = (now - dt.timedelta(hours=2)).hour
        ahead = (now + dt.timedelta(hours=2)).hour
        looked = (now - dt.timedelta(hours=1)).strftime("%Y-%m-%dT%H:%M:%SZ")
        self.report(started_at=looked)
        # The slot two hours ago came before the last look (an hour ago): not due.
        due = {p["domain"]: p for p in run_snapshots.read_plan(self.job, default_hour=past)}
        self.assertFalse(due["mesh.example"]["scheduled"])
        # The slot two hours ahead is today's, not passed; yesterday's came before the look: not due.
        due = {p["domain"]: p for p in run_snapshots.read_plan(self.job, default_hour=ahead)}
        self.assertFalse(due["mesh.example"]["scheduled"])
        # A last look from three hours ago is before the slot two hours ago: due.
        self.sql("UPDATE wiki_snapshot_state SET last_attempt_at = now() - interval '3 hours'")
        due = {p["domain"]: p for p in run_snapshots.read_plan(self.job, default_hour=past)}
        self.assertTrue(due["mesh.example"]["scheduled"])

    def test_rebuild_now_is_cleared_only_by_a_run_that_started_after_it(self):
        self.sql("INSERT INTO wiki_snapshot_state (domain, rebuild_requested_at, rebuild_requested_by) "
                 "VALUES ('mesh.example', '2029-06-01T00:00:00Z', 'sub-admin')")
        self.assertTrue(self.plan()["mesh.example"]["requested"])
        self.report(started_at="2029-05-31T23:59:00Z")
        self.assertTrue(self.plan()["mesh.example"]["requested"])
        self.report(started_at="2029-06-01T00:05:00Z")
        self.assertFalse(self.plan()["mesh.example"]["requested"])
        self.assertEqual(self.sql("SELECT coalesce(rebuild_requested_by, '-') FROM wiki_snapshot_state"), "-")

    def test_after_n_publishes_counts_from_the_last_look(self):
        # The fixture publishes mesh.example pages on 2026-12-01 and 2026-12-02.
        self.sql("INSERT INTO wiki_snapshot_state (domain, after_publishes, last_attempt_at, schedule_saved_at) "
                 "VALUES ('mesh.example', 2, '2026-11-30T00:00:00Z', now())")
        self.assertTrue(self.plan()["mesh.example"]["publishes"])
        self.sql("UPDATE wiki_snapshot_state SET last_attempt_at = '2026-12-01T12:00:00Z'")
        self.assertFalse(self.plan()["mesh.example"]["publishes"])

    def test_a_failure_keeps_the_last_good_build(self):
        self.report(outcome="built", built_at="2029-01-01T03:17:00Z", file="mesh.example_wiki_20290101T031700Z.zim",
                    pages=5, attachments=1, size_bytes=1234, sha256="ab" * 32,
                    current_file="mesh.example_wiki_20290101T031700Z.zim", snapshots_json='[{"file":"x"}]')
        self.report(outcome="failed", error="zimcheck exited 1")
        row = self.sql("SELECT last_outcome, last_file, last_pages, last_failure_reason, current_file, "
                       "last_failure_at IS NOT NULL FROM wiki_snapshot_state")
        self.assertEqual(row, "failed|mesh.example_wiki_20290101T031700Z.zim|5|zimcheck exited 1|"
                              "mesh.example_wiki_20290101T031700Z.zim|t")

    def test_a_rollback_request_is_listed_and_cleared_when_done(self):
        self.sql("INSERT INTO wiki_snapshot_state (domain, rollback_requested_file, rollback_requested_at) "
                 "VALUES ('mesh.example', 'mesh.example_wiki_20290101T031700Z.zim', '2029-06-01T00:00:00Z')")
        self.assertEqual(self.plan()["mesh.example"]["rollback_file"], "mesh.example_wiki_20290101T031700Z.zim")
        self.report(started_at="2029-06-01T00:05:00Z")
        self.assertIsNotNone(self.plan()["mesh.example"]["rollback_file"])
        self.report(started_at="2029-06-01T00:05:00Z", outcome="rolled_back", rollback_done="1")
        self.assertIsNone(self.plan()["mesh.example"]["rollback_file"])

    def test_a_quote_in_a_reason_is_stored_as_text(self):
        pages = self.sql("SELECT count(*) FROM wiki_page")
        self.report(outcome="failed", error="it's \"broken\"'; DROP TABLE wiki_page; --")
        self.assertEqual(self.sql("SELECT last_failure_reason FROM wiki_snapshot_state"),
                         "it's \"broken\"'; DROP TABLE wiki_page; --")
        self.assertEqual(self.sql("SELECT count(*) FROM wiki_page"), pages)

    def test_rebuild_now_builds_once_and_rollback_holds_until_a_new_publish(self):
        if not HAVE_ZIM:
            if REQUIRE_TOOLS:
                raise RuntimeError("WIKI_SNAPSHOT_REQUIRE_TOOLS=1 but zim-tools are missing")
            self.skipTest("zim-tools not installed")
        noon = dt.datetime.now(UTC)
        with tempfile.TemporaryDirectory() as snaps:
            env = {"WIKI_SNAPSHOT_DIR": snaps}
            self.assertEqual(run_snapshots.run(env, psql=self.job, now=noon), 0)
            first = os.readlink(Path(snaps) / "mesh.example" / "current.zim")
            self.assertEqual(self.sql("SELECT last_outcome || '|' || last_file || '|' || current_file "
                                      "FROM wiki_snapshot_state WHERE domain = 'mesh.example'"),
                             f"built|{first}|{first}")
            # Nothing is due now: the next run does nothing.
            self.assertEqual(run_snapshots.run(env, psql=self.job, now=noon), 0)
            self.assertEqual(self.sql("SELECT last_outcome FROM wiki_snapshot_state WHERE domain = 'mesh.example'"),
                             "built")
            # A publish, then Rebuild now: a second snapshot.
            self.sql("UPDATE wiki_page SET published_html = published_html || '<p>new</p>', published_at = now() "
                     "WHERE domain = 'mesh.example' AND slug = 'getting-started'")
            self.sql("UPDATE wiki_snapshot_state SET rebuild_requested_at = now() WHERE domain = 'mesh.example'")
            time.sleep(1.1)
            self.assertEqual(run_snapshots.run(env, psql=self.job, now=noon), 0)
            second = os.readlink(Path(snaps) / "mesh.example" / "current.zim")
            self.assertNotEqual(second, first)
            # Roll back to the first; a later Rebuild now with no new publish keeps it.
            self.sql(f"UPDATE wiki_snapshot_state SET rollback_requested_file = '{first}', "
                     "rollback_requested_at = now() WHERE domain = 'mesh.example'")
            time.sleep(1.1)
            self.assertEqual(run_snapshots.run(env, psql=self.job, now=noon), 0)
            self.assertEqual(os.readlink(Path(snaps) / "mesh.example" / "current.zim"), first)
            self.sql("UPDATE wiki_snapshot_state SET rebuild_requested_at = now() WHERE domain = 'mesh.example'")
            time.sleep(1.1)
            self.assertEqual(run_snapshots.run(env, psql=self.job, now=noon), 0)
            self.assertEqual(os.readlink(Path(snaps) / "mesh.example" / "current.zim"), first)
            self.assertEqual(self.sql("SELECT last_outcome || '|' || current_file FROM wiki_snapshot_state "
                                      "WHERE domain = 'mesh.example'"), f"unchanged|{first}")
            listed = json.loads(self.sql("SELECT snapshots_json FROM wiki_snapshot_state WHERE domain = 'mesh.example'"))
            self.assertEqual([r["file"] for r in listed], [second, first])


if __name__ == "__main__":
    unittest.main()
