"""Offline recovery tests. Run with python3 ops/test-backup-cache.py."""
import fcntl
import gzip
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("backup-cache.sh").resolve()
sys.path.insert(0, str(SCRIPT.parents[1] / "export-worker"))
from delivery_journal import DeliveryJournal, ScheduledDeliveryJournal


class BackupCacheTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.base = self.root / "fixture data"
        self.cache = self.base / "cache/messages.db"
        self.cache.parent.mkdir(parents=True)
        self.backups = self.base / "backups"
        self.backups.mkdir()
        self.previous = self.backups / "messages-old.db.gz"
        self.previous.write_bytes(gzip.compress(b"previous snapshot"))
        os.utime(self.previous, (100, 100))
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.seed(self.cache, "cached")

    @staticmethod
    def seed(path, value):
        db = sqlite3.connect(path)
        try:
            db.execute("CREATE TABLE fixture(value TEXT)")
            db.execute("INSERT INTO fixture VALUES (?)", (value,))
            db.commit()
        finally:
            db.close()

    def install(self, command, script):
        executable = self.bin / command
        executable.write_text("#!/bin/bash\nset -eu\n" + script)
        executable.chmod(0o700)

    def backup(self, keep="1", required=False, script=SCRIPT):
        env = os.environ.copy()
        env.pop("REQUIRE_DASHBOARD_DB", None)
        if required is not None:
            env["REQUIRE_DASHBOARD_DB"] = "1" if required else "0"
        return subprocess.run(
            ["bash", str(script)], cwd=self.root, timeout=20, text=True, capture_output=True,
            env=env | {
                "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
                "TELEGRAM_CLEANER_BASE": str(self.base),
                "BACKUP_LOCKFILE": str(self.root / "lock"),
                "BACKUP_KEEP": keep,
                "PREVIOUS": str(self.previous),
            },
        )

    def assert_previous_only(self):
        self.assertEqual(list(self.backups.iterdir()), [self.previous])
        self.assertEqual(gzip.decompress(self.previous.read_bytes()), b"previous snapshot")

    def test_backup_cannot_race_a_migration_after_ssh_disconnect(self):
        import fcntl
        directory = self.cache.parent / ".cache-migration"
        directory.mkdir()
        with (directory / "lock").open("xb") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            self.assertNotEqual(self.backup().returncode, 0)
        self.assert_previous_only()

    def test_standalone_backup_requires_a_ledger_by_default(self):
        dashboard = self.base / "dashboard/dashboard.db"
        dashboard.parent.mkdir()
        previous = self.backups / "dashboard-old.db.gz"
        previous.write_bytes(b"last known good")
        for missing in (True, False):
            if not missing:
                self.seed(dashboard, "unrelated")
            result = self.backup(required=None)
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertNotIn("backup cycle complete", result.stdout)
            self.assertEqual(list(self.backups.glob("dashboard-*.db.gz")), [previous])
            self.assertEqual(previous.read_bytes(), b"last known good")

    def test_full_backup_waits_for_active_financial_snapshot(self):
        dashboard = self.base / "dashboard"
        dashboard.mkdir()
        self.seed(dashboard / "dashboard.db", "dashboard")
        env = os.environ | {"TELEGRAM_CLEANER_BASE": str(self.base), "REQUIRE_DASHBOARD_DB": "0",
                            "BACKUP_LOCKFILE": str(self.root / "lock")}
        with (dashboard / ".backup.lock").open("w+") as lock:
            fcntl.lockf(lock, fcntl.LOCK_SH)
            with subprocess.Popen(["bash", str(SCRIPT)], env=env, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True) as full:
                try:
                    with self.assertRaises(subprocess.TimeoutExpired):
                        full.wait(timeout=0.5)
                    self.assert_previous_only()
                finally:
                    fcntl.lockf(lock, fcntl.LOCK_UN)
                out, err = full.communicate(timeout=10)
                self.assertEqual(full.returncode, 0, err)
                self.assertIn("backup cycle complete", out)
                self.assertEqual(len(list(self.backups.glob("dashboard-*.db.gz"))), 1)

    def test_snapshot_waits_for_exclusive_lock_and_includes_committed_change(self):
        # A RESERVED lock (BEGIN IMMEDIATE) still permits a reader. Use the
        # rollback journal's exclusive phase to actually block sqlite3 .backup.
        db = sqlite3.connect(self.cache)
        self.addCleanup(db.close)
        db.execute("BEGIN EXCLUSIVE")
        db.execute("UPDATE fixture SET value = 'committed'")
        env = os.environ | {"TELEGRAM_CLEANER_BASE": str(self.base), "REQUIRE_DASHBOARD_DB": "0",
                            "BACKUP_LOCKFILE": str(self.root / "lock"), "BACKUP_KEEP": "1"}
        with subprocess.Popen(["bash", str(SCRIPT)], env=env, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as backup:
            try:
                with self.assertRaises(subprocess.TimeoutExpired):
                    backup.wait(timeout=0.5)
                self.assertTrue(self.previous.is_file())
            finally:
                db.commit()
            _, err = backup.communicate(timeout=10)
            self.assertEqual(backup.returncode, 0, err)
        self.assertFalse(self.previous.exists())
        restored = self.root / "restored.db"
        restored.write_bytes(gzip.decompress(next(self.backups.glob("messages-*.db.gz")).read_bytes()))
        with sqlite3.connect(restored) as snapshot:
            self.assertEqual(snapshot.execute("SELECT value FROM fixture").fetchone(), ("committed",))

    def test_legacy_user_repair_is_rehearsed_without_changing_archive(self):
        dashboard = self.base / "dashboard/dashboard.db"
        dashboard.parent.mkdir()
        schema = SCRIPT.parents[1] / "src/main/resources/db/changelog"
        with sqlite3.connect(dashboard) as db:
            db.executescript((schema / "db.changelog-master.sql").read_text())
            db.executescript((schema / "recap-passes.sql").read_text())
            db.executescript("""
                CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT);
                INSERT INTO chats VALUES(1,'chat','chat',NULL,NULL,NULL,'2026-01-01','2026-01-01');
                INSERT INTO export_events(task_id,bot_user_id,chat_ref_id,started_at,status,messages_count,bytes_count)
                  VALUES('old',42,1,'2026-01-01','COMPLETED',7,80);
                INSERT INTO dashboard_users(username,password_hash,role,bot_user_id,telegram_id,created_at)
                  VALUES('fixture','','USER',43,43,'2026-01-02');
                INSERT INTO chat_subscriptions(bot_user_id,chat_ref_id,period_hours,desired_time_msk,
                    since_date,last_confirm_at,created_at,updated_at)
                  VALUES(44,1,24,'12:00','2026-01-01','2026-01-01','2026-01-01','2026-01-02');
            """)
        result = self.backup(required=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        archive = next(self.backups.glob("dashboard-*.db.gz"))
        restored = self.root / "restore.db"
        restored.write_bytes(gzip.decompress(archive.read_bytes()))
        with sqlite3.connect(restored) as db:
            self.assertEqual(len(db.execute("PRAGMA foreign_key_check").fetchall()), 3)
            db.execute("PRAGMA foreign_keys=ON")
            for _ in range(2):
                db.executescript((schema / "recover-bot-users.sql").read_text())
            self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
            self.assertEqual(db.execute("SELECT bot_user_id,total_exports,total_messages,total_bytes "
                                        "FROM bot_users ORDER BY 1").fetchall(),
                             [(42, 1, 7, 80), (43, 0, 0, 0), (44, 0, 0, 0)])
        with sqlite3.connect(dashboard) as db:
            self.assertEqual(db.execute("SELECT count(*) FROM bot_users").fetchone(), (0,))
            db.execute("INSERT INTO DATABASECHANGELOG VALUES('recover-bot-users','app')")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        with sqlite3.connect(dashboard) as db:
            db.execute("DELETE FROM DATABASECHANGELOG")
            db.execute("DELETE FROM chats")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        self.assertTrue(archive.exists())

    def test_missing_export_chats_preserve_events_and_cannot_retarget_subscriptions(self):
        dashboard = self.base / "dashboard/dashboard.db"
        dashboard.parent.mkdir()
        schema = SCRIPT.parents[1] / "src/main/resources/db/changelog"
        with sqlite3.connect(dashboard) as db:
            db.executescript((schema / "db.changelog-master.sql").read_text())
            db.executescript((schema / "recap-passes.sql").read_text())
            db.executescript("""
                CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT);
                INSERT INTO DATABASECHANGELOG VALUES('recover-bot-users','app');
                INSERT INTO bot_users(bot_user_id,first_seen,last_seen) VALUES(42,'2026-01-01','2026-01-01');
                INSERT INTO chats VALUES(1,'real','real',NULL,NULL,NULL,'2026-01-01','2026-01-01');
            """)
            db.executemany("INSERT INTO export_events(task_id,bot_user_id,chat_ref_id,started_at,status) "
                           "VALUES(?,42,?,?,'COMPLETED')",
                           [(str(i), 1 if i == 0 else 10 + i % 2, f"2026-01-{i+1:02}") for i in range(14)])
            events = db.execute("SELECT * FROM export_events ORDER BY id").fetchall()
        # Rehearse from the files actually shipped to the host, without a checkout.
        repo = SCRIPT.parents[1]
        candidate = self.root / "candidate"
        workflow = (repo / ".github/workflows/build.yml").read_text()
        bundle = next(line.strip() for line in workflow.splitlines()
                      if line.strip().startswith("source: docker-compose.prod.yml,"))
        for path in bundle.removeprefix("source: ").split(","):
            if path == ".env":
                continue
            (candidate / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(repo / path, candidate / path)
        result = self.backup(required=True, script=candidate / "ops/backup-cache.sh")
        self.assertEqual(result.returncode, 0, result.stderr)
        archive = next(self.backups.glob("dashboard-*.db.gz"))
        restored = self.root / "restore.db"
        restored.write_bytes(gzip.decompress(archive.read_bytes()))
        with sqlite3.connect(restored) as db:
            self.assertEqual(len(db.execute("PRAGMA foreign_key_check").fetchall()), 13)
            db.execute("PRAGMA foreign_keys=ON")
            for _ in range(2):
                db.executescript((schema / "recover-export-chats.sql").read_text())
            self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
            self.assertEqual(db.execute("SELECT * FROM export_events ORDER BY id").fetchall(), events)
            self.assertEqual(db.execute("SELECT id,canonical_chat_id,first_seen,last_seen FROM chats ORDER BY id").fetchall(),
                             [(1, 'real', '2026-01-01', '2026-01-01'),
                              (10, 'missing-chat:10', '2026-01-03', '2026-01-13'),
                              (11, 'missing-chat:11', '2026-01-02', '2026-01-14')])
        with sqlite3.connect(dashboard) as db:
            db.execute("INSERT INTO DATABASECHANGELOG VALUES('recover-export-chats','app')")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        with sqlite3.connect(dashboard) as db:
            db.execute("DELETE FROM DATABASECHANGELOG")
            db.execute("""INSERT INTO chat_subscriptions(bot_user_id,chat_ref_id,period_hours,desired_time_msk,
                          since_date,last_confirm_at,created_at,updated_at)
                          VALUES(42,10,24,'12:00','2026-01-01','2026-01-01','2026-01-01','2026-01-02')""")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        self.assertTrue(archive.exists())

    def test_existing_install_requires_a_restorable_ledger(self):
        dashboard = self.base / "dashboard/dashboard.db"
        dashboard.parent.mkdir()
        previous = self.backups / "dashboard-old.db.gz"
        previous.write_bytes(b"retain this backup")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        self.seed(dashboard, "unrelated")
        self.assertNotEqual(self.backup(required=True).returncode, 0)
        self.assertTrue(previous.exists())
        with sqlite3.connect(dashboard) as db:
            db.execute("CREATE TABLE recap_orders(charge TEXT, remaining INTEGER)")
            db.execute("INSERT INTO recap_orders VALUES('paid',87)")
        result = self.backup(required=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        restored = self.root / "restore.db"
        restored.write_bytes(gzip.decompress(next(self.backups.glob("dashboard-*.db.gz")).read_bytes()))
        with sqlite3.connect(restored) as db:
            self.assertEqual(db.execute("SELECT * FROM recap_orders").fetchall(), [("paid", 87)])

    def test_invalid_retention_cannot_remove_the_last_checkpoint(self):
        for keep in ["0", "-1", "1-1", "abc", "18446744073709551616"]:
            with self.subTest(keep=keep):
                result = self.backup(keep)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assert_previous_only()

    def test_successful_compressor_exit_does_not_prove_archive_integrity(self):
        for wrong_payload in [False, True]:
            with self.subTest(wrong_payload=wrong_payload):
                # Simulate both a broken stream and a valid gzip of unrelated data.
                produce = "printf wrong" + (" | /usr/bin/gzip -c" if wrong_payload else "")
                self.install("gzip", f"""
case "$1" in
    -f) {produce} > "$2.gz" ;;
    -c) {produce} ;;
    *) exec /usr/bin/gzip "$@" ;;
esac
""")
                result = self.backup()
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assert_previous_only()

    def test_rotation_failure_is_reported_with_both_archives_intact(self):
        self.install("rm", """
for file in "$@"; do
    if [[ "$file" == "$PREVIOUS" ]]; then exit 1; fi
done
exec /usr/bin/rm "$@"
""")
        result = self.backup()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(self.previous, list(self.backups.iterdir()))
        self.assertEqual(len(list(self.backups.glob("messages-*.db.gz"))), 2)
        self.assertNotIn("rotated out:", result.stdout)

    def test_failed_inventory_never_rotates_a_partial_list(self):
        self.install("find", '/usr/bin/find "$@"\nexit 1\n')
        result = self.backup()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertTrue(self.previous.is_file())

    def test_worker_journal_checkpoint_restores_delivery_fences_and_pending_ack_from_wal(self):
        parts = self.cache.with_name("scheduled-delivery.db")
        finals = self.cache.with_name("delivery-finalizations.db")
        ScheduledDeliveryJournal(parts)
        DeliveryJournal(finals)
        # Keep the writers open: copying the plain .db would miss committed WAL pages.
        with sqlite3.connect(parts) as a, sqlite3.connect(finals) as b:
            for db in (a, b):
                self.addCleanup(db.close)
                self.assertEqual(db.execute("PRAGMA journal_mode=WAL").fetchone(), ("wal",))
                db.execute("PRAGMA wal_autocheckpoint=0")
            a.executescript("""
                INSERT INTO scheduled_delivery_parts VALUES('run_a:file', '[101]'),('run_b:file', NULL);
            """)
            b.executescript("""
                INSERT INTO scheduled_delivery_acks VALUES('run_a', 42, 'delivery_a');
            """)
            result = self.backup()
            self.assertEqual(result.returncode, 0, result.stderr)
            published = list(self.backups.glob("worker-journals-*.tar"))
            self.assertEqual(len(published), 1, result.stdout)
            self.assertEqual(published[0].stat().st_mode & 0o777, 0o600)
            with tarfile.open(published[0]) as bundle:
                self.assertCountEqual(bundle.getnames(), [p.name + ".gz" for p in (parts, finals)])
                for source, table, rows in [
                    (parts, "scheduled_delivery_parts", [("run_a:file", "[101]"), ("run_b:file", None)]),
                    (finals, "scheduled_delivery_acks", [("run_a", 42, "delivery_a")]),
                ]:
                    member = bundle.getmember(source.name + ".gz")
                    self.assertEqual(member.mode & 0o777, 0o600)
                    restored = self.root / source.name
                    with bundle.extractfile(member) as stream:
                        restored.write_bytes(gzip.decompress(stream.read()))
                    with sqlite3.connect(restored) as db:
                        self.assertEqual(db.execute("PRAGMA integrity_check").fetchone(), ("ok",))
                        self.assertEqual(db.execute(f"SELECT * FROM {table} ORDER BY 1").fetchall(), rows)

    def test_partial_worker_journal_backup_cannot_replace_last_complete_checkpoint(self):
        parts = self.cache.with_name("scheduled-delivery.db")
        finals = self.cache.with_name("delivery-finalizations.db")
        ScheduledDeliveryJournal(parts)
        DeliveryJournal(finals)
        first = self.backup()
        self.assertEqual(first.returncode, 0, first.stderr)
        archives = list(self.backups.glob("worker-journals-*.tar"))
        self.assertEqual(len(archives), 1, first.stdout)
        original = archives[0].read_bytes()
        for broken in ("corrupt", "missing"):
            if broken == "corrupt":
                finals.write_bytes(b"unreadable SQLite journal")
            else:
                finals.unlink()
            with self.subTest(broken=broken):
                failed = self.backup()
                self.assertNotEqual(failed.returncode, 0, failed.stdout)
                self.assertNotIn("backup cycle complete", failed.stdout)
                self.assertEqual(list(self.backups.glob("worker-journals-*.tar")), archives)
                self.assertEqual(archives[0].read_bytes(), original)

    def test_link_to_another_valid_journal_preserves_the_previous_checkpoint(self):
        journal = self.cache.with_name("scheduled-delivery.db")
        ScheduledDeliveryJournal(journal)
        first = self.backup()
        self.assertEqual(first.returncode, 0, first.stderr)
        previous = next(self.backups.glob("worker-journals-*.tar"))
        data = previous.read_bytes()
        other = self.root / "other.db"
        ScheduledDeliveryJournal(other)
        journal.unlink()
        journal.symlink_to(other)
        result = self.backup()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("expected worker journal file", result.stderr)
        self.assertEqual(list(self.backups.glob("worker-journals-*.tar")), [previous])
        self.assertEqual(previous.read_bytes(), data)

    def test_valid_sqlite_with_wrong_journal_identity_keeps_last_restorable_set(self):
        parts = self.cache.with_name("scheduled-delivery.db")
        finals = self.cache.with_name("delivery-finalizations.db")
        ScheduledDeliveryJournal(parts)
        DeliveryJournal(finals).store_scheduled_ack("run", 42, "receipt")
        result = self.backup()
        self.assertEqual(result.returncode, 0, result.stderr)
        previous = next(self.backups.glob("worker-journals-*.tar"))
        original = previous.read_bytes()
        for swapped, other in ((parts, finals), (finals, parts)):
            saved = swapped.read_bytes()
            swapped.write_bytes(other.read_bytes())
            # After an accidental restore, even opening the worker can create
            # the expected (but empty) schema alongside the wrong journal.
            for reopened in (False, True):
                with self.subTest(path=swapped.name, reopened=reopened):
                    if reopened:
                        (ScheduledDeliveryJournal if swapped == parts else DeliveryJournal)(swapped)
                    result = self.backup()
                    self.assertNotEqual(result.returncode, 0, result.stdout)
                    self.assertEqual(list(self.backups.glob("worker-journals-*.tar")), [previous])
                    self.assertEqual(previous.read_bytes(), original)
            swapped.write_bytes(saved)

    def test_invalid_worker_keys_or_columns_cannot_displace_a_valid_backup(self):
        parts = self.cache.with_name("scheduled-delivery.db")
        finals = self.cache.with_name("delivery-finalizations.db")
        ScheduledDeliveryJournal(parts)
        DeliveryJournal(finals).store_scheduled_ack("run", 42, "receipt")
        self.assertEqual(self.backup().returncode, 0)
        previous = next(self.backups.glob("worker-journals-*.tar"))
        original = previous.read_bytes()
        for path, damage in (
            (parts, "ALTER TABLE scheduled_delivery_parts RENAME TO old; "
                    "CREATE TABLE scheduled_delivery_parts AS SELECT * FROM old"),
            (parts, "ALTER TABLE scheduled_completions DROP COLUMN parts_snapshot"),
            (finals, "ALTER TABLE scheduled_delivery_acks DROP COLUMN delivery_id"),
            (finals, "ALTER TABLE scheduled_ack_retry DROP COLUMN next_attempt"),
            (finals, "ALTER TABLE confirmed_deliveries RENAME TO old; "
                     "CREATE TABLE confirmed_deliveries(task_id TEXT, payload TEXT, PRIMARY KEY(task_id,payload))"),
        ):
            with self.subTest(damage=damage):
                saved = path.read_bytes()
                with sqlite3.connect(path) as db:
                    db.executescript(damage)
                result = self.backup()
                path.write_bytes(saved)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(list(self.backups.glob("worker-journals-*.tar")), [previous])
                self.assertEqual(previous.read_bytes(), original)

    def test_pre_upgrade_worker_journals_remain_eligible_for_backup(self):
        # Earliest supported versions predate the completion and ACK tables.
        with sqlite3.connect(self.cache.with_name("scheduled-delivery.db")) as db:
            db.execute("CREATE TABLE scheduled_delivery_parts(part_key TEXT PRIMARY KEY, message_ids TEXT)")
        with sqlite3.connect(self.cache.with_name("delivery-finalizations.db")) as db:
            db.execute("CREATE TABLE confirmed_deliveries(task_id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        result = self.backup()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(list(self.backups.glob("worker-journals-*.tar"))), 1)

    def test_failed_worker_bundle_verification_preserves_previous_set(self):
        ScheduledDeliveryJournal(self.cache.with_name("scheduled-delivery.db"))
        first = self.backup()
        self.assertEqual(first.returncode, 0, first.stderr)
        previous = next(self.backups.glob("worker-journals-*.tar"))
        data = previous.read_bytes()
        self.install("tar", 'if [[ "$1" == -df ]]; then exit 1; fi\nexec /usr/bin/tar "$@"')
        result = self.backup()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(list(self.backups.glob("worker-journals-*.tar")), [previous])
        self.assertEqual(previous.read_bytes(), data)

    def test_lazy_journal_can_be_absent_until_first_use_and_rotation_keeps_complete_sets(self):
        DeliveryJournal(self.cache.with_name("delivery-finalizations.db"))
        for _ in range(2):
            result = self.backup()
            self.assertEqual(result.returncode, 0, result.stderr)
        archives = list(self.backups.glob("worker-journals-*.tar"))
        self.assertEqual(len(archives), 1)
        with tarfile.open(archives[0]) as bundle:
            self.assertEqual(bundle.getnames(), ["delivery-finalizations.db.gz"])
        ScheduledDeliveryJournal(self.cache.with_name("scheduled-delivery.db"))
        result = self.backup()
        self.assertEqual(result.returncode, 0, result.stderr)
        archives = list(self.backups.glob("worker-journals-*.tar"))
        self.assertEqual(len(archives), 1)
        with tarfile.open(archives[0]) as bundle:
            self.assertCountEqual(bundle.getnames(), ["delivery-finalizations.db.gz", "scheduled-delivery.db.gz"])

    def test_empty_or_corrupt_source_does_not_replace_a_checkpoint(self):
        for content in [b"", b"not a database"]:
            with self.subTest(content=content):
                self.cache.write_bytes(content)
                result = self.backup()
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assert_previous_only()

    def test_cannot_inherit_the_deploy_lock_as_a_backup_lock(self):
        # The production SSH shell already holds fd 9 on .production-deploy.lock.
        result = subprocess.run(
            ["bash", "-c", 'exec 9>.production-deploy.lock; exec bash "$1"', "test", str(SCRIPT)],
            cwd=self.root, timeout=20, text=True, capture_output=True,
            env=os.environ | {
                "TELEGRAM_CLEANER_BASE": str(self.base),
                "BACKUP_LOCKFILE": str(self.root / "missing/lock"),
                "BACKUP_KEEP": "1",
            },
        )
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assert_previous_only()

    def test_failed_publication_cleans_up_temporary_archives(self):
        self.install("mv", "exit 1\n")
        result = self.backup()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assert_previous_only()

    def test_missing_database_is_allowed_on_first_install(self):
        self.cache.unlink()
        result = self.backup()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_previous_only()

    def test_snapshots_are_restorable_and_rotation_is_per_database(self):
        dashboard = self.base / "dashboard/dashboard.db"
        dashboard.parent.mkdir()
        self.seed(dashboard, "dashboard")
        for _ in range(2):
            result = self.backup("2")
            self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.backups.stat().st_mode & 0o777, 0o700)
        self.assertFalse(self.previous.exists())
        self.assertEqual(len(list(self.backups.iterdir())), 4)
        for name, value in [("messages", "cached"), ("dashboard", "dashboard")]:
            files = list(self.backups.glob(name + "-*.db.gz"))
            self.assertEqual(len(files), 2)
            for archive in files:
                self.assertEqual(archive.stat().st_mode & 0o777, 0o600)
                restored = self.root / archive.stem
                with gzip.open(archive, "rb") as source, restored.open("wb") as target:
                    shutil.copyfileobj(source, target)
                db = sqlite3.connect(restored)
                try:
                    self.assertEqual(db.execute("PRAGMA integrity_check").fetchone(), ("ok",))
                    self.assertEqual(db.execute("SELECT value FROM fixture").fetchone(), (value,))
                finally:
                    db.close()


if __name__ == "__main__":
    unittest.main()
