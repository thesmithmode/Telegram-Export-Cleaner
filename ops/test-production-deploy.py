#!/usr/bin/env python3
"""Offline regression tests for production compose selection and preflight."""
import io
import json
import tarfile
import uuid
import zipfile
import os
import sqlite3
import socket
import shutil
import subprocess
import tempfile
import textwrap
import time
import unittest
from pathlib import Path

from deployment_test_fixture import ComposeFixture


LIBRARY = Path(__file__).resolve().with_name("production-compose.sh")


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=90).strip()


def setUpModule():
    if os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("GUARD_RUNNER") != "github-hosted":
        raise RuntimeError("Deployment tests require a disposable GitHub-hosted runner")
    os.environ.pop("DOCKER_CONTEXT", None)
    os.environ["DOCKER_HOST"] = "unix:///var/run/docker.sock"
    names = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
    if any(name.startswith("telegram-export-") for name in names):
        raise RuntimeError("Deployment container names already in use")
    docker("image", "inspect", "python:3.11-slim")
    docker("image", "inspect", "redis:7-alpine")
    existing = subprocess.run(["docker", "image", "inspect", "cache-check:ci"],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if existing.returncode == 0:
        raise RuntimeError("Deployment test image tag already in use")
    subprocess.run(["docker", "build", "--network=none", "-t", "cache-check:ci", "-f", "-",
                    str(LIBRARY.parent.parent / "export-worker")],
                   input="FROM python:3.11-slim\nWORKDIR /app\nCOPY cache_schema.py message_cache.py ./\n",
                   text=True, check=True, timeout=120, env=os.environ | {"DOCKER_BUILDKIT": "0"})
    image_id = docker("image", "inspect", "--format", "{{.Id}}", "cache-check:ci")

    def remove_own_image():
        current = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", "cache-check:ci"],
                                 capture_output=True, text=True)
        if current.returncode == 0 and current.stdout.strip() == image_id:
            subprocess.run(["docker", "image", "rm", "cache-check:ci"], check=True)

    unittest.addModuleCleanup(remove_own_image)


class CacheDeployTests(unittest.TestCase):
    def test_cache_cutover_only_between_stop_and_first_possible_start(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        markers = ["deployment_cache_preflight", '"$RELEASE_GUARD" >', "--no-start python-worker",
                   "CANDIDATE_WORKER_ID=$(docker inspect", "deployment_cache_migrate",
                   "CANDIDATE_WORKER_MAY_HAVE_RUN=1", "deployment_start_candidate_worker"]
        positions = [workflow.index(marker) for marker in markers]
        self.assertEqual(positions, sorted(positions))
        rollback = workflow.split("rollback() {", 1)[1].split("# If pull/up fails", 1)[0]
        self.assertLess(rollback.index("CACHE_START_BLOCKED"), rollback.index("previous_compose"))

    def test_checkpoint_write_failure_allows_rollback_before_migration(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        cutover = workflow.split("            CACHE_START_BLOCKED=1\n            cache_stage_checkpoint", 1)
        self.assertEqual(len(cutover), 1, "checkpoint failure must not block rollback")
        cutover = workflow.split("            cache_stage_checkpoint", 1)[1].split(
            "            if ! deployment_cache_migrate", 1)[0]
        self.assertIn("rollback", cutover)
        self.assertIn("CACHE_START_BLOCKED=1", cutover)

    def test_previous_cache_checkpoint_preserves_committed_wal_and_rejects_owners(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "messages.db"
            setup = """import os, sqlite3, sys
c = sqlite3.connect(sys.argv[1])
c.execute('PRAGMA journal_mode=WAL')
c.execute('PRAGMA wal_autocheckpoint=0')
c.execute('CREATE TABLE messages (data TEXT, format_version INTEGER)')
c.commit()
c.execute("INSERT INTO messages VALUES ('committed', 1)")
c.commit()
os._exit(0)
"""
            subprocess.run(["python3", "-c", setup, str(path)], check=True)
            self.assertTrue(Path(str(path) + "-wal").exists())
            script = r"""
                source "$LIBRARY"
                CACHE_VOLUME=$VOLUME PREV_WORKER_ID=cache-check:ci
                CACHE_SCHEMA=$(cache_image_schema "$PREV_WORKER_ID") || exit 1
                [[ $CACHE_SCHEMA =~ ^[0-9a-f]{64}$ ]] || exit 1
                cache_previous_compatible installed
            """
            env = os.environ | {"LIBRARY": str(LIBRARY.with_name("cache-deploy.sh")), "VOLUME": root}
            # The production ownership check needs to inspect all host processes.
            command = ["bash", "-c", script]
            if os.geteuid() != 0:
                command = ["sudo", "-n", "env", "LIBRARY=" + env["LIBRARY"], "VOLUME=" + root, *command]
            with sqlite3.connect(path) as holder:
                holder.execute("SELECT data FROM messages").fetchall()
                result = subprocess.run(command, env=env, capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("Cache still open", result.stderr)
                self.assertTrue(Path(str(path) + "-wal").exists())
            holder.close()
            subprocess.run(["python3", "-c", setup.replace("CREATE TABLE", "CREATE TABLE IF NOT EXISTS")
                            .replace("committed", "second"), str(path)], check=True)
            self.assertTrue(Path(str(path) + "-wal").exists())
            files = [root, *Path(root).iterdir()]
            subprocess.run(["sudo", "-n", "chgrp", "999", *files], check=True)
            for file in files:
                os.chmod(file, 0o770 if file == root else 0o660)
            result = subprocess.run(command, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            with sqlite3.connect(path) as db:
                self.assertEqual(db.execute("SELECT data FROM messages ORDER BY rowid").fetchall(), [("committed",), ("second",)])

    def test_interrupted_cutover_keeps_promoted_checkpoint(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        selection = workflow.split("# Only a successful inventory", 1)[1].split("# if-форма", 1)[0]
        selection = textwrap.dedent(selection.split("\n", 1)[1])
        self.assertLess(workflow.index("cache_stage_checkpoint"), workflow.index("deployment_cache_migrate"))
        script = r"""
            set -euo pipefail
            source "$LIBRARY"
            source "$(dirname "$LIBRARY")/cache-deploy.sh"
            DEPLOY_PREVIOUS=$DEPLOY_ROOT/promoted
            DEPLOY_CANDIDATE=$DEPLOY_ROOT/.deploy-100-1
            PREV_JAVA_ID=$(docker image inspect --format '{{.Id}}' python:3.11-slim)
            PREV_WORKER_ID=$(docker image inspect --format '{{.Id}}' cache-check:ci)
            CACHE_IMAGE=$PREV_JAVA_ID
            CANDIDATE_WORKER_ID=$(docker inspect --format '{{.Id}}' telegram-export-worker)
            old_java=$PREV_JAVA_ID old_worker=$PREV_WORKER_ID
            cache_stage_checkpoint
            DEPLOY_CANDIDATE=$DEPLOY_ROOT/.deploy-100-2
            case "$CASE" in
              changed-java|changed-worker)
                name=telegram-export-worker
                if [[ $CASE == changed-java ]]; then name=telegram-export-java-bot; fi
                docker rename "$name" "$name-old"
                docker create --network none --name "$name" "$CACHE_IMAGE" sleep 60 > "$DEPLOY_ROOT/replacement-id" ;;
              started) docker start "$CANDIDATE_WORKER_ID" ;;
              checkpoint) sed -i "4s/$old_java/unrelated/" "$DEPLOY_ROOT/.cache-cutover" ;;
              promoted) DEPLOY_PREVIOUS=$DEPLOY_ROOT/.deploy-100-1 ;;
              key) echo AI_MASTER_KEY=other > "$DEPLOY_CANDIDATE/.env" ;;
            esac
        """ + selection + r"""
            [[ $PREV_JAVA_ID == "$old_java" && $PREV_WORKER_ID == "$old_worker" ]]
            [[ $CACHE_RECOVERY_WORKER == "$CANDIDATE_WORKER_ID" && $CACHE_START_BLOCKED == 1 ]]
        """
        for case in ("retry", "changed-java", "changed-worker", "started", "checkpoint", "promoted", "key"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as root:
                for name in ("promoted", ".deploy-100-1", ".deploy-100-2"):
                    folder = Path(root) / name
                    folder.mkdir()
                    (folder / ".env").write_text("AI_MASTER_KEY=same\n")
                (Path(root) / "promoted/docker-compose.prod.yml").write_text(json.dumps({
                    "services": {"java-bot": {"image": "python:3.11-slim"},
                                 "python-worker": {"image": "cache-check:ci"}}}))
                names = ("telegram-export-java-bot", "telegram-export-worker")
                existing = set(docker("ps", "-a", "--format", "{{.Names}}").splitlines())
                self.assertFalse(existing & set(names + tuple(name + "-old" for name in names)))
                owned = []
                try:
                    for name in names:
                        owned.append(docker("create", "--name", name, "--network", "none", "python:3.11-slim", "sleep", "60"))
                    result = subprocess.run(["bash", "-c", script], text=True, capture_output=True, timeout=45,
                                            env=os.environ | dict(LIBRARY=str(LIBRARY), CASE=case, DEPLOY_ROOT=root))
                finally:
                    replacement = Path(root) / "replacement-id"
                    if replacement.exists() and replacement.read_text().strip():
                        owned.append(replacement.read_text().strip())
                    for container in owned:
                        docker("rm", "-f", container)
                self.assertEqual(result.returncode == 0, case == "retry", result.stderr + result.stdout)

    def test_cache_budget_reserves_health_and_rollback(self):
        result = subprocess.run(["bash", "-ec", f"""
            source {LIBRARY}
            CACHE_MIGRATION_SECONDS=120 CACHE_RESTORE_SECONDS=30
            deployment_cache_budget 1500 2000 0
            deployment_cache_budget 1090 2000 0 80
            if deployment_cache_budget 1089 2000 0 80; then exit 1; fi
            if deployment_cache_budget 1500 2000 0 120; then exit 1; fi
            if deployment_cache_budget 900 2000 0; then exit 1; fi
            if deployment_cache_budget 1500 120 0; then exit 1; fi
            if deployment_cache_budget 1150 2000 180; then exit 1; fi
            if CACHE_MIGRATION_SECONDS=181 deployment_cache_budget 1500 2000 0; then exit 1; fi
        """], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_cache_preflight_reports_stage_without_configuration(self):
        script = r"""
            set -euo pipefail
            source "$LIBRARY"
            source "$(dirname "$LIBRARY")/cache-deploy.sh"
            BACKUP_LOCKFILE="$HOST_DATA_PATH/lock"
            PREV_WORKER_ID=python:3.11-slim CACHE_SHA=revision CACHE_TRIALS=
            DEPLOY_ROOT=$HOST_DATA_PATH DEPLOY_CANDIDATE=$HOST_DATA_PATH
            deployment_cache_preflight
        """
        with tempfile.TemporaryDirectory() as root:
            (Path(root) / ".env").touch()
            (Path(root) / "docker-compose.prod.yml").write_text(json.dumps({"services": {
                "python-worker": {"image": "cache-check:ci", "volumes": [f"{root}/cache:/data/cache"],
                                  "environment": {"CACHE_DB_PATH": "/data/cache/messages.db",
                                                  "EXPORT_MIN_FREE_DISK_MB": "512", "PRIVATE": "private-value"}}}}))
            for stage in ("cache path", "previous worker schema"):
                result = subprocess.run(["bash", "-c", script], capture_output=True, text=True,
                                        env=dict(os.environ, LIBRARY=str(LIBRARY), HOST_DATA_PATH=root))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(stage, result.stderr)
                self.assertNotIn("private-value", result.stderr + result.stdout)
                (Path(root) / "cache").mkdir(exist_ok=True)

    def test_cache_trials_require_three_sufficient_runs(self):
        with tempfile.TemporaryDirectory() as volume:
            (Path(volume) / "messages.db").write_bytes(bytes(1048577))
            names = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
            self.assertNotIn("telegram-export-redis", names)
            redis = docker("create", "--network", "none", "--name", "telegram-export-redis",
                           "redis:7-alpine", "redis-server", "--save", "", "--appendonly", "no")
            self.addCleanup(subprocess.run, ["docker", "rm", "-f", redis], check=True,
                            stdout=subprocess.DEVNULL)
            docker("start", redis)
            deadline = time.monotonic() + 15
            while subprocess.run(["docker", "exec", redis, "redis-cli", "ping"],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
                if time.monotonic() >= deadline:
                    self.fail("Redis did not become ready")
                time.sleep(0.05)
            result = subprocess.run(["bash", "-ec", f"""
                source {LIBRARY}
                source {LIBRARY.with_name("cache-deploy.sh")}
                CACHE_VOLUME={volume}
                RELEASE_GUARD={LIBRARY.with_name("release-queue-guard.sh")}
                CACHE_END=$(( $(cache_now) + 1500 ))
                if CACHE_TRIALS=10:5:2,20:6:2 cache_calibrate; then exit 1; fi
                if CACHE_TRIALS=10:5:1,20:6:2,21:6:2 cache_calibrate; then exit 1; fi
                CACHE_TRIALS=10:5:3,20:7:2,21:6:4 cache_calibrate
                [[ $CACHE_MIGRATION_SECONDS == 28 && $CACHE_RESTORE_SECONDS == 10 ]]
                [[ $CACHE_TRIAL_MAX_BYTES == 2097152 ]]
                truncate -s 1048576 "$CACHE_VOLUME/messages.db-wal"
                if CACHE_TRIALS=10:5:3,20:7:2,21:6:4 cache_calibrate; then exit 1; fi
            """])
            self.assertEqual(result.returncode, 0)

    def test_migration_inventory_failure_or_orphan_blocks_backup(self):
        command = ["bash", "-ec", 'source "$LIBRARY"; deployment_cache_idle']
        env = os.environ | {"LIBRARY": str(LIBRARY)}
        with tempfile.TemporaryDirectory() as root:
            unavailable = env | {"DOCKER_HOST": f"unix://{root}/absent.sock"}
            self.assertNotEqual(subprocess.run(command, env=unavailable).returncode, 0)
        name = "telegram-export-cache-migration"
        container = docker("create", "--name", name, "--network", "none", "cache-check:ci")
        try:
            self.assertNotEqual(subprocess.run(command, env=env).returncode, 0)
            docker("rename", container, "deployment-normal-" + uuid.uuid4().hex)
            self.assertEqual(subprocess.run(command, env=env).returncode, 0)
        finally:
            docker("rm", "-f", container)


class ImageCompatibilityTests(unittest.TestCase):
    def compatibility_image(self, missing):
        images = getattr(self, "_compatibility_images", None)
        if images is None:
            images = self._compatibility_images = {}
        if missing in images:
            return images[missing]
        entries = {
            "db/changelog/ai-analysis.sql": "--changeset app:named-connections\n",
            "db/changelog/god-mode.sql": "--changeset app:god-mode-from-lifetime-premium\n",
            "db/changelog/recap-recurring.sql": "--changeset app:recap-revoked-holds\n",
            "db/changelog/recap-quota.sql": "--changeset app:recap-job-schedule\n",
            "db/changelog/db.changelog-root.yaml": (
                "  id: subscription-resume-revokes-dispatch\n"
                "  id: subscription-restore-run-at\n"),
            "com/tcleaner/ai/ReceiptFallback.class": "fixture",
        }
        jar = io.BytesIO()
        with zipfile.ZipFile(jar, "w") as archive:
            for path, content in entries.items():
                if missing in path:
                    continue
                if missing in content:
                    content = "".join(line for line in content.splitlines(keepends=True)
                                      if missing not in line)
                archive.writestr("BOOT-INF/classes/" + path, content)
        build = io.BytesIO()
        with tarfile.open(fileobj=build, mode="w") as archive:
            for name, data in {
                "Dockerfile": ("FROM redis:7-alpine\nLABEL fixture=" + uuid.uuid4().hex +
                               "\nCOPY app.jar /app/app.jar\n").encode(),
                "app.jar": jar.getvalue(),
            }.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        image = subprocess.check_output(["docker", "build", "--network=none", "-q", "-"],
                                        input=build.getvalue(), timeout=120,
                                        env=os.environ | {"DOCKER_BUILDKIT": "0"}).decode().strip()
        self.addCleanup(subprocess.run, ["docker", "image", "rm", image], check=True)
        images[missing] = image
        return image

    def test_named_connection_guard_fails_closed_and_allows_compatible_images(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "dashboard.db"
            def check(mode, image_ok=True):
                script = r"""
                    source "$LIBRARY"
                    deployment_check_java_compatibility "$DB" "$IMAGE"
                """
                return subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                    env={**os.environ, "LIBRARY": str(LIBRARY), "DB": str(db),
                         "IMAGE": self.compatibility_image("unrelated" if image_ok else "named-connections"),
                         "REQUIRE_DASHBOARD_DB": mode}).returncode
            self.assertEqual(check("0", False), 0)
            self.assertNotEqual(check("1", True), 0)
            with sqlite3.connect(db) as conn:
                conn.execute("CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT, FILENAME TEXT)")
            self.assertEqual(check("1", False), 0)
            with sqlite3.connect(db) as conn:
                conn.execute("INSERT INTO DATABASECHANGELOG VALUES (?, ?, ?)",
                             ("named-connections", "app", "db/changelog/ai-analysis.sql"))
            self.assertNotEqual(check("1", False), 0)
            self.assertEqual(check("1", True), 0)
            with sqlite3.connect(db) as conn:
                conn.execute("UPDATE DATABASECHANGELOG SET FILENAME='ai-analysis.sql'")
            self.assertNotEqual(check("1", False), 0)
            db.write_bytes(b"corrupt")
            self.assertNotEqual(check("1", True), 0)

    def test_java_compatibility_requires_support_only_for_outstanding_state(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "dashboard.db"
            receipt = Path(tmp) / "dashboard.db.receipt-00000000-0000-0000-0000-000000000001"

            def check(missing):
                script = r"""
                    source "$LIBRARY"
                    deployment_check_java_compatibility "$DB" "$IMAGE"
                """
                result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                    env={**os.environ, "LIBRARY": str(LIBRARY), "DB": str(db),
                         "IMAGE": self.compatibility_image(missing)})
                return result.returncode == 0

            with sqlite3.connect(db) as conn:
                conn.execute("PRAGMA journal_mode=WAL")
                conn.execute("CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT, FILENAME TEXT)")
                conn.execute("INSERT INTO DATABASECHANGELOG VALUES ('named-connections','app','ai-analysis.sql')")
                conn.execute("CREATE TABLE recap_job_allocations(revoked INTEGER)")
                conn.execute("CREATE TABLE recap_jobs(stage TEXT, schedule_revision TEXT, schedule_run INTEGER)")
                conn.execute("INSERT INTO recap_job_allocations VALUES(0)")
                conn.execute("INSERT INTO recap_jobs VALUES('queued',NULL,NULL)")
                conn.commit()
                conn.execute("CREATE TABLE export_premium(god_mode INTEGER,history_access INTEGER)")
                conn.execute("INSERT INTO export_premium VALUES(0,0)")
                conn.commit()
                self.assertFalse(check("god-mode-from-lifetime-premium"))
                conn.execute("UPDATE export_premium SET history_access=1")
                conn.commit()
                self.assertTrue(check("god-mode-from-lifetime-premium"))
                self.assertTrue(check("recap-revoked-holds"))
                self.assertTrue(check("recap-job-schedule"))
                conn.execute("UPDATE recap_job_allocations SET revoked=1")
                conn.execute("UPDATE recap_jobs SET schedule_revision='revision', schedule_run=123")
                conn.commit()
                self.assertFalse(check("recap-revoked-holds"))
                self.assertFalse(check("recap-job-schedule"))
                self.assertTrue(check("ReceiptFallback.class"))
                receipt.touch()
                self.assertFalse(check("ReceiptFallback.class"))
                self.assertTrue(check("unrelated"))
                conn.execute("UPDATE recap_jobs SET stage='delivery'")
                conn.commit()
                self.assertTrue(check("recap-job-schedule"))
                self.assertEqual(conn.execute("SELECT revoked FROM recap_job_allocations").fetchone(), (1,))
                self.assertTrue(receipt.exists())
                conn.execute("CREATE TABLE chat_subscriptions(dispatch_revoked INTEGER, status TEXT)")
                conn.execute("INSERT INTO chat_subscriptions VALUES (0,'ACTIVE')")
                conn.commit()
                self.assertTrue(check("subscription-resume-revokes-dispatch"))
                conn.execute("UPDATE chat_subscriptions SET dispatch_revoked=1")
                conn.commit()
                self.assertFalse(check("subscription-resume-revokes-dispatch"))
                conn.execute("UPDATE chat_subscriptions SET status='PAUSED'")
                conn.commit()
                self.assertFalse(check("subscription-resume-revokes-dispatch"))
                conn.execute("UPDATE chat_subscriptions SET status='ARCHIVED'")
                conn.commit()
                self.assertTrue(check("subscription-resume-revokes-dispatch"))

                conn.execute("ALTER TABLE chat_subscriptions ADD COLUMN restore_run_at TEXT")
                conn.execute("UPDATE chat_subscriptions SET status='ACTIVE', dispatch_revoked=0")
                conn.commit()
                self.assertTrue(check("subscription-restore-run-at"))
                conn.execute("UPDATE chat_subscriptions SET restore_run_at='2026-02-01'")
                conn.commit()
                self.assertFalse(check("subscription-restore-run-at"))
                conn.execute("UPDATE chat_subscriptions SET status='PAUSED'")
                conn.commit()
                self.assertFalse(check("subscription-restore-run-at"))
                conn.execute("UPDATE chat_subscriptions SET status='ARCHIVED'")
                conn.commit()
                self.assertTrue(check("subscription-restore-run-at"))



class ProductionComposeTests(unittest.TestCase):
    def test_named_connection_guard_covers_deploy_and_stopped_rollback(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        rollback = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        self.assertLess(rollback.index('candidate_compose stop java-bot'),
                        rollback.index('deployment_check_java_compatibility'))
        self.assertLess(rollback.index('deployment_check_java_compatibility'),
                        rollback.index('IMAGE_TAG=rollback previous_compose'))
        deploy = workflow.split('            if ! candidate_compose pull;', 1)[1]
        self.assertLess(deploy.index('deployment_check_java_compatibility'),
                        deploy.index('candidate_compose up -d --remove-orphans'))

    def test_rebuild_uses_a_new_tag_for_both_images_and_promotion(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        self.assertEqual(workflow.count("format=long,suffix=-${{ github.run_id }}-${{ github.run_attempt }}"), 2)
        self.assertEqual(workflow.count("IMAGE_TAG: ${{ needs.docker.outputs.image_tag }}"), 2)
        self.assertIn('"$ref:latest" "$ref:$IMAGE_TAG"', workflow)

    def test_rollback_stops_java_and_never_starts_incompatible_image(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        block = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        rollback = "rollback() {" + textwrap.dedent(block) + "\nrollback"
        images = {supported: ImageCompatibilityTests.compatibility_image(
            self, "unrelated" if supported else "named-connections") for supported in (False, True)}
        for supported, stop_ok, key in ((False, True, "old-key"), (True, True, "old-key"),
                                         (True, False, "old-key"), (True, True, "rotated-key")):
            with self.subTest(supported=supported, stop_ok=stop_ok, key=key):
                fixture = ComposeFixture(self)
                dashboard = fixture.root / "dashboard"
                dashboard.mkdir()
                database = dashboard / "dashboard.db"
                with sqlite3.connect(database) as conn:
                    conn.execute("CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT, FILENAME TEXT)")
                    conn.execute("INSERT INTO DATABASECHANGELOG VALUES (?, ?, ?)",
                                 ("named-connections", "app", "db/changelog/ai-analysis.sql"))
                    conn.execute("CREATE TABLE preserved(value TEXT)")
                    conn.execute("INSERT INTO preserved VALUES ('retained')")
                previous_file = fixture.root / "docker-compose.prod.yml"
                previous = json.loads(previous_file.read_text())
                previous["services"]["java-bot"]["image"] = images[supported]
                previous_file.write_text(json.dumps(previous))
                (fixture.root / ".env").write_text("IMAGE_TAG=previous\nAI_MASTER_KEY=old-key\n")
                (fixture.candidate / ".env").write_text(f"IMAGE_TAG=candidate\nAI_MASTER_KEY={key}\n")
                names = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
                self.assertFalse({"telegram-export-java-bot", "telegram-export-worker"} & set(names))
                started = fixture.run("candidate_compose up -d --no-deps java-bot python-worker")
                self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
                java = docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot")
                if not stop_ok:
                    docker("pause", java)
                    self.addCleanup(subprocess.run, ["docker", "unpause", java], check=False,
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                env = {"HOST_DATA_PATH": str(fixture.root), "PREV_JAVA_ID": images[supported],
                       "PREV_WORKER_ID": docker("image", "inspect", "--format", "{{.Id}}", "python:3.11-slim"),
                       "CANDIDATE_WORKER_MAY_HAVE_RUN": "0", "REQUIRE_DASHBOARD_DB": "1"}
                result = fixture.run(rollback, extra_env=env)
                allowed = supported and stop_ok and key == "old-key"
                self.assertEqual(result.returncode == 0, allowed, result.stdout + result.stderr)
                if allowed:
                    self.assertNotEqual(docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
                    self.assertEqual(docker("inspect", "--format", "{{.Image}}", "telegram-export-java-bot"),
                                     images[supported])
                    self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", "telegram-export-worker"),
                                     "running")
                else:
                    self.assertEqual(docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
                    self.assertNotEqual(docker("inspect", "--format", "{{.State.Status}}", java), "running")
                with sqlite3.connect(database) as conn:
                    self.assertEqual(conn.execute("SELECT value FROM preserved").fetchall(), [("retained",)])
                if not stop_ok:
                    docker("unpause", java)
                fixture.cleanup()

    def test_backup_error_never_publishes_or_rotates_an_empty_database(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            (base / "cache").mkdir()
            source = base / "cache/messages.db"
            with sqlite3.connect(source) as db:
                db.execute("CREATE TABLE messages(id INTEGER PRIMARY KEY)")
                db.execute("INSERT INTO messages VALUES(17)")
            db.close()
            env = os.environ | {"TELEGRAM_CLEANER_BASE": tmp, "REQUIRE_DASHBOARD_DB": "0",
                                "BACKUP_LOCKFILE": tmp + "/lock", "BACKUP_KEEP": "1"}
            command = ["bash", str(LIBRARY.with_name("backup-cache.sh"))]
            subprocess.run(command, env=env, check=True, capture_output=True, timeout=10)
            previous, = (base / "backups").iterdir()
            archive = previous.read_bytes()
            source.write_bytes(b"invalid SQLite header" * 256)
            result = subprocess.run(command, env=env, capture_output=True, timeout=10)
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn(b"SQLite backup failed for messages", result.stderr)
            self.assertIn(b"not a database", result.stderr)
            self.assertEqual(list((base / "backups").iterdir()), [previous])
            self.assertEqual(previous.read_bytes(), archive)

    def test_interruption_after_worker_removal_restores_checkpoint(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        switch = workflow.split("            RELEASE_GUARD_HANDOFF=$(mktemp)", 1)[1]
        switch = textwrap.dedent(switch.split('            HEALTH_OK=""', 1)[0])
        rollback = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        rollback = "rollback() {" + textwrap.dedent(rollback)
        image = docker("image", "inspect", "--format", "{{.Id}}", "python:3.11-slim")
        for signal in ("HUP", "INT", "TERM"):
            with self.subTest(signal=signal):
                fixture = ComposeFixture(self)
                fixture.start_guard_stack()
                old_worker = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                dashboard = fixture.root / "dashboard"
                dashboard.mkdir()
                database = dashboard / "dashboard.db"
                with sqlite3.connect(database) as conn:
                    conn.execute("CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT, FILENAME TEXT)")
                    conn.execute("CREATE TABLE preserved(value TEXT)")
                    conn.execute("INSERT INTO preserved VALUES ('retained')")
                environment = {"RELEASE_GUARD": str(LIBRARY.with_name("release-queue-guard.sh")),
                               "DRAIN_TIMEOUT_SECONDS": "0", "CACHE_RECOVERY_WORKER": "",
                               "CACHE_START_BLOCKED": "0", "CACHE_MODE": "",
                               "HOST_DATA_PATH": str(fixture.root), "REQUIRE_DASHBOARD_DB": "0",
                               "PREV_JAVA_ID": image, "PREV_WORKER_ID": image}
                result = fixture.run(rollback + "\nRELEASE_GUARD_HANDOFF=$(mktemp)\n" + switch +
                                     "\nkill -" + signal + " $$", extra_env=environment)
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual(result.stdout.count("Откат стека на предыдущие образы"), 1, result.stdout)
                new_worker = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                self.assertNotEqual(new_worker, old_worker)
                self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", new_worker), "running")
                self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", "telegram-export-java-bot"),
                                 "running")
                with sqlite3.connect(database) as conn:
                    self.assertEqual(conn.execute("SELECT value FROM preserved").fetchall(), [("retained",)])
                fixture.cleanup()

    def test_recovery_must_finish_before_compose_can_remove_the_worker(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        switch = workflow.split("            RELEASE_GUARD_HANDOFF=$(mktemp)", 1)[1]
        switch = textwrap.dedent(switch.split("            # ── Post-deploy smoke test", 1)[0])
        block = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        rollback = "rollback() {" + textwrap.dedent(block)
        for damaged in (False, True):
            with self.subTest(damaged=damaged):
                fixture = ComposeFixture(self)
                image = self.build_cache_image(fixture)
                fixture.start_guard_stack(worker_image=image, worker_started=False)
                cache = fixture.root / "cache"
                cache.mkdir()
                self.addCleanup(self.restore_cache_owner, cache, image)
                worker = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                self.prepare_interrupted_cache(cache, image, worker)
                if damaged:
                    docker("run", "--rm", "--network", "none", "--user", "0:0", "--mount",
                           f"type=bind,src={cache},dst=/data/cache", image,
                           "chmod", "000", "/data/cache/.cache-migration/state.json")
                image_id = docker("image", "inspect", "--format", "{{.Id}}", image)
                env = {"CACHE_VOLUME": str(cache), "CACHE_IMAGE": image_id, "CACHE_SHA": "a" * 40,
                       "CACHE_MODE": "pending", "CACHE_RESERVE": "512", "CACHE_MIGRATION_SECONDS": "90",
                       "CACHE_RESTORE_SECONDS": "60", "CACHE_RECOVERY_WORKER": worker,
                       "CACHE_RECOVERY_IMAGE": image_id, "CACHE_START_BLOCKED": "1",
                       "HOST_DATA_PATH": str(fixture.root), "PREV_JAVA_ID": image_id,
                       "PREV_WORKER_ID": image_id, "RELEASE_GUARD": str(LIBRARY.with_name("release-queue-guard.sh")),
                       "DRAIN_TIMEOUT_SECONDS": "0", "CANDIDATE_WORKER_MAY_HAVE_RUN": "0"}
                setup = ("cache_container_flags\nCACHE_FLAGS+=(--mount \"type=bind,src=$CACHE_VOLUME,dst=/data/cache\" "
                         "-e CACHE_APPROVAL=1 -e CACHE_TRIAL_MAX_BYTES=134217728 -e CACHE_RESTORE_SECONDS=60)\n"
                         "CACHE_FRESH=()\nCACHE_SCHEMA=$(cache_image_schema \"$CACHE_IMAGE\")\n"
                         "CACHE_END=$(( $(cache_now) + 1500 ))\n")
                result = fixture.run(rollback + "\n" + setup + "RELEASE_GUARD_HANDOFF=$(mktemp)\n" + switch +
                                     "\nexit 42", extra_env=env, root=True)
                self.assertEqual(result.returncode, 1 if damaged else 42, result.stdout + result.stderr)
                current = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                self.assertEqual(current == worker, damaged, result.stdout + result.stderr)
                expected = "created" if damaged else "running"
                self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", current), expected)
                if damaged:
                    self.assertIn("FAIL: interrupted cache cutover unresolved", result.stdout)
                    self.assertIn("worker restart blocked", result.stdout)
                else:
                    self.assertIn("Откат стека на предыдущие образы", result.stdout)
                check = docker("run", "--rm", "--network", "none", "--user", "999:999", "--mount",
                               f"type=bind,src={cache},dst=/data/cache", image, "python", "-c",
                               "import sqlite3; d=sqlite3.connect('/data/cache/messages.db'); "
                               "print(d.execute('select data from messages where msg_id=7').fetchone()[0].hex()); "
                               "print(d.execute('pragma auto_vacuum').fetchone()[0])")
                self.assertEqual(check.splitlines(), ["616263", "0" if damaged else "2"])
                docker("run", "--rm", "--network", "none", "--user", "0:0", "--mount",
                       f"type=bind,src={cache},dst=/data/cache", image, "test", "-f",
                       "/data/cache/.cache-migration/state.json")
                fixture.cleanup()

    def build_cache_image(self, fixture):
        build = fixture.root / "build"
        build.mkdir()
        for name in ("cache_migration.py", "cache_journal.py", "cache_snapshot.py",
                     "cache_schema.py", "message_cache.py"):
            shutil.copyfile(LIBRARY.parent.parent / "export-worker" / name, build / name)
        (build / "Dockerfile").write_text("FROM python:3.11-slim\nWORKDIR /app\nCOPY . /app/\n")
        tag = fixture.project + ":cache"
        subprocess.run(["docker", "build", "--network", "none", "-t", tag, str(build)],
                       env=os.environ | {"DOCKER_BUILDKIT": "0"}, check=True, capture_output=True, timeout=180)
        self.addCleanup(self.remove_cache_image, fixture, tag)
        return tag

    @staticmethod
    def restore_cache_owner(cache, image):
        subprocess.run(["docker", "run", "--rm", "--network", "none", "--user", "0:0",
                        "--mount", f"type=bind,src={cache},dst=/data/cache", image, "chown", "-R",
                        f"{os.getuid()}:{os.getgid()}", "/data/cache"], check=True,
                       stdout=subprocess.DEVNULL, timeout=30)

    @staticmethod
    def remove_cache_image(fixture, tag):
        fixture.cleanup()
        subprocess.run(["docker", "image", "rm", tag], check=False,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def prepare_interrupted_cache(self, cache, image, worker):
        setup = ("import os, sqlite3; from cache_schema import CACHE_SCHEMA; "
                 "os.chown('/data/cache',999,999); os.chmod('/data/cache',0o700); "
                 "os.setgid(999); os.setuid(999); os.umask(0o077); "
                 "db=sqlite3.connect('/data/cache/messages.db'); db.execute('PRAGMA page_size=8192'); "
                 "db.execute('PRAGMA auto_vacuum=NONE'); db.executescript(CACHE_SCHEMA); "
                 "db.executemany('INSERT INTO cache_metadata(key,value) VALUES (?,?)',"
                 "[('canonical_content_version','2'),('date_coverage_semantics_version','2'),"
                 "('artifact_invalidation','1')]); "
                 "db.execute(\"INSERT INTO messages(chat_id,topic_id,msg_id,msg_ts,data) VALUES (1,0,7,42,x'616263')\"); "
                 "db.commit(); db.execute('PRAGMA wal_checkpoint(TRUNCATE)'); db.close()")
        mount = f"type=bind,src={cache},dst=/data/cache"
        docker("run", "--rm", "--network", "none", "--user", "0:0", "--mount", mount, image, "python", "-c", setup)
        name = "telegram-export-cache-migration"
        self.assertNotIn(name, docker("ps", "-a", "--format", "{{.Names}}").splitlines())
        container = docker("run", "-d", "--rm", "--name", name, "--network", "none", "--user", "999:999",
                           "--mount", mount, "-e", "CACHE_APPROVAL=1", "-e", "EXPORT_MIN_FREE_DISK_MB=512",
                           "--entrypoint", "python", image, "-B", "cache_migration.py", "a" * 40, worker, "120")
        try:
            deadline = time.monotonic() + 90
            while True:
                logs = subprocess.run(["docker", "logs", container], capture_output=True, text=True, timeout=10)
                if '"step": "await_host"' in logs.stdout:
                    break
                self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", container), "running",
                                 logs.stdout + logs.stderr)
                self.assertLess(time.monotonic(), deadline, logs.stdout + logs.stderr)
                time.sleep(0.05)
        finally:
            subprocess.run(["docker", "kill", container], check=False, capture_output=True, timeout=15)
        deadline = time.monotonic() + 15
        while name in docker("ps", "-a", "--format", "{{.Names}}").splitlines():
            self.assertLess(time.monotonic(), deadline, "migration container was not removed")
            time.sleep(0.05)
        pending = docker("run", "--rm", "--network", "none", "--user", "999:999", "--mount", mount,
                         "-e", "EXPORT_MIN_FREE_DISK_MB=512", "--entrypoint", "python", image, "-B",
                         "cache_migration.py", "a" * 40, worker, "30", "--preflight")
        self.assertEqual(pending, "pending")


class DeploymentPolicyTests(unittest.TestCase):
    def test_candidate_secrets_are_private_even_if_ssh_deploy_never_starts(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        before_copy = workflow.split("      - name: Copy deployment files to server", 1)[0]
        self.assertIn('mkdir -m 700 -- "$candidate"', before_copy)
        self.assertIn('.deploy-${{ github.run_id }}-${{ github.run_attempt }}', before_copy)
        self.assertIn('umask 077', before_copy)
        # A separate SCP container must be able to read the runner's file.
        self.assertLess(before_copy.index('} > .env'), before_copy.index('run: chmod 644 .env'))
        upload, remote = workflow.split("      - name: SSH Deploy", 1)
        self.assertIn("source: docker-compose.prod.yml,.env,", upload)
        self.assertLess(remote.index('chmod 600 "$DEPLOY_CANDIDATE/.env"'), remote.index("deployment_preflight"))

    def test_java_migration_has_at_least_the_compose_grace_period(self):
        import re
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        readiness = workflow.split('            HEALTH_OK=""', 1)[1].split('if [ -z "$HEALTH_OK"', 1)[0]
        tries = int(re.search(r'seq 1 (\d+)', readiness)[1])
        delay = int(re.search(r'sleep (\d+)', readiness)[1])
        self.assertGreaterEqual((tries - 1) * delay, 150)

    def test_existing_data_mounts_must_match_before_backup(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        for mode in ("first", "match", "dashboard", "cache", "unavailable"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                for name in ("dashboard", "cache", "other"):
                    (root / name).mkdir()
                owned = []
                try:
                    names = ("telegram-export-java-bot", "telegram-export-worker")
                    self.assertFalse(set(names) & set(docker("ps", "-a", "--format", "{{.Names}}")
                                                     .splitlines()))
                    if mode not in ("first", "unavailable"):
                        for name, directory, destination in zip(names, ("dashboard", "cache"),
                                                                ("/data/stats", "/data/cache")):
                            source = root / ("other" if mode == directory else directory)
                            container = docker("create", "--network", "none", "--name", name,
                                               "--mount", f"type=bind,src={source},dst={destination}",
                                               "-e", "DASHBOARD_DB_PATH=/data/stats/dashboard.db",
                                               "redis:7-alpine", "sleep", "300")
                            owned.append(container)
                    script = r"""
                        source "$LIBRARY"
                        unset REQUIRE_DASHBOARD_DB
                        deployment_check_data_mounts "$BASE"
                        [[ "$REQUIRE_DASHBOARD_DB" == "$EXPECTED" ]]
                    """
                    env = {**os.environ, "LIBRARY": str(LIBRARY), "BASE": tmp,
                           "EXPECTED": "0" if mode == "first" else "1"}
                    if mode == "unavailable":
                        env["DOCKER_HOST"] = f"unix://{root / 'missing.sock'}"
                    result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True, env=env)
                    self.assertEqual(result.returncode == 0, mode in ("first", "match"), result.stderr)
                finally:
                    for container in owned:
                        subprocess.run(["docker", "rm", "-f", container], check=True,
                                       stdout=subprocess.DEVNULL)
        self.assertLess(workflow.index('deployment_check_data_mounts "$HOST_DATA_PATH"'),
                        workflow.index('TELEGRAM_CLEANER_BASE="$HOST_DATA_PATH" "$BACKUP_SCRIPT"'))

    def test_mount_inspection_failure_is_not_a_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            names = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
            self.assertNotIn("telegram-export-java-bot", names)
            dashboard = Path(tmp) / "dashboard"
            dashboard.mkdir()
            container = docker("create", "--network", "none", "--name", "telegram-export-java-bot",
                               "--mount", f"type=bind,src={dashboard},dst=/data/stats",
                               "-e", "DASHBOARD_DB_PATH=/data/stats/dashboard.db",
                               "python:3.11-slim", "sleep", "300")
            self.addCleanup(subprocess.run, ["docker", "rm", "-f", container], check=False,
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            inventory = docker("ps", "-a", "--format", "{{.Names}}")
            self.assertIn("telegram-export-java-bot", inventory.splitlines())
            self.assertIn("DASHBOARD_DB_PATH=/data/stats/dashboard.db",
                          docker("inspect", "--format", "{{range .Config.Env}}{{println .}}{{end}}", container))
            docker("rm", "-f", container)
            for phase in ("deployment_check_data_mounts_inventory", "deployment_check_data_mount_bindings"):
                script = f'set -o pipefail; source "$LIBRARY"; {phase} "$BASE" "$INVENTORY"'
                result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                                        env=os.environ | {"LIBRARY": str(LIBRARY), "BASE": tmp,
                                                          "INVENTORY": inventory})
                self.assertNotEqual(result.returncode, 0, result.stderr)

    def test_missing_ledger_with_database_remnants_is_not_a_first_install(self):
        for suffix in ("-wal", "-shm", "-journal", ".receipt-001"):
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as tmp:
                dashboard = Path(tmp) / "dashboard"
                dashboard.mkdir()
                (dashboard / ("dashboard.db" + suffix)).touch()
                script = r"""
                    source "$LIBRARY"
                    unset REQUIRE_DASHBOARD_DB
                    deployment_check_data_mounts "$BASE"
                    [[ $REQUIRE_DASHBOARD_DB == 1 ]]
                    ! deployment_check_java_compatibility "$BASE/dashboard/dashboard.db" example:image
                """
                result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                    env={**os.environ, "LIBRARY": str(LIBRARY), "BASE": tmp, "DEPLOY_ROOT": tmp})
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_only_current_main_can_publish_latest_and_deploy(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        build, deploy = workflow.split("\n  deploy:", 1)
        self.assertNotIn("type=raw,value=latest", build)
        self.assertEqual(build.count("latest=false"), 2)
        self.assertLess(deploy.index("deployment_require_head"), deploy.index("Copy deployment files"))
        self.assertLess(deploy.index("deployment_promote"), deploy.index("Publish latest"))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            git_env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
            git_env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null",
                           GIT_ALLOW_PROTOCOL="file", GIT_TEMPLATE_DIR=str(root / "empty-template"))
            (root / "empty-template").mkdir()
            origin = root / "origin.git"
            checkout = root / "checkout"
            subprocess.run(["git", "init", "--bare", str(origin)], check=True, capture_output=True, env=git_env)
            subprocess.run(["git", "init", str(checkout)], check=True, capture_output=True, env=git_env)
            subprocess.run(["git", "remote", "add", "origin", str(origin)], cwd=checkout,
                           check=True, capture_output=True, env=git_env)
            tree = subprocess.run(["git", "--git-dir", str(origin), "hash-object", "-t", "tree", "-w", "--stdin"],
                                  input="", text=True, capture_output=True, check=True, env=git_env).stdout.strip()
            commit = (f"tree {tree}\nauthor Fixture <fixture@example.invalid> 1 +0000\n"
                      "committer Fixture <fixture@example.invalid> 1 +0000\n\nfixture\n")
            current = subprocess.run(["git", "--git-dir", str(origin), "hash-object", "-t", "commit", "-w", "--stdin"],
                                     input=commit, text=True, capture_output=True, check=True, env=git_env).stdout.strip()
            subprocess.run(["git", "--git-dir", str(origin), "update-ref", "refs/heads/main", current],
                           check=True, capture_output=True, env=git_env)
            for candidate, expected in ((current, True), ("a" * 40, False)):
                with self.subTest(candidate=candidate):
                    result = subprocess.run(["bash", "-ec", 'source "$LIBRARY"; deployment_require_head "$CANDIDATE"; echo mutated'],
                                            cwd=checkout, env=git_env | {"LIBRARY": str(LIBRARY), "CANDIDATE": candidate},
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual("mutated" in result.stdout, expected, result.stdout + result.stderr)
            subprocess.run(["git", "--git-dir", str(origin), "update-ref", "-d", "refs/heads/main"],
                           check=True, capture_output=True, env=git_env)
            missing = subprocess.run(["bash", "-ec", 'source "$LIBRARY"; deployment_require_head "$CANDIDATE"; echo mutated'],
                                     cwd=checkout, env=git_env | {"LIBRARY": str(LIBRARY), "CANDIDATE": current},
                                     capture_output=True, text=True, timeout=10)
            self.assertNotEqual(missing.returncode, 0)
            self.assertNotIn("mutated", missing.stdout)

    def test_redirect_cannot_mask_a_broken_https_dashboard(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        smoke = workflow.split('            case "$DOMAIN" in', 1)[1]
        smoke = 'case "$DOMAIN" in' + smoke.split('            echo "=== END TRAEFIK DIAGNOSTICS', 1)[0]
        block = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        rollback = "rollback() {" + textwrap.dedent(block)
        for response in ("missing", "bad-gateway", "default", "login"):
            with self.subTest(response=response), tempfile.TemporaryDirectory() as tmp:
                fixture = ComposeFixture(self)
                nginx, cert = self.start_dashboard_nginx(Path(tmp), response)
                try:
                    for directory in (fixture.root, fixture.candidate):
                        with (directory / ".env").open("a") as env_file:
                            env_file.write("AI_MASTER_KEY=fixture-key\n")
                    started = fixture.run("candidate_compose up -d --no-deps java-bot python-worker")
                    self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
                    original = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                    image = docker("image", "inspect", "--format", "{{.Id}}", "python:3.11-slim")
                    env = {"DOMAIN": "fixture.example", "CURL_CA_BUNDLE": str(cert),
                           "HOST_DATA_PATH": str(fixture.root), "PREV_JAVA_ID": image,
                           "PREV_WORKER_ID": image, "CANDIDATE_WORKER_MAY_HAVE_RUN": "0"}
                    result = fixture.run(rollback + "\n" + smoke + "\necho start-worker", extra_env=env)
                    valid = response == "login"
                    self.assertEqual(result.returncode == 0, valid, result.stdout + result.stderr)
                    self.assertEqual("start-worker" in result.stdout, valid, result.stdout)
                    worker = docker("inspect", "--format", "{{.Id}}", "telegram-export-worker")
                    self.assertEqual(worker == original, valid, result.stdout + result.stderr)
                    self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", worker), "running")
                finally:
                    subprocess.run(["sudo", "-n", "nginx", "-c", str(Path(tmp) / "nginx.conf"),
                                    "-s", "stop"], check=True, timeout=15)
                    nginx.wait(timeout=15)
                    fixture.cleanup()

    def start_dashboard_nginx(self, root, response):
        for port in (80, 443):
            with socket.socket() as probe:
                probe.bind(("127.0.0.1", port))
        root.chmod(0o755)
        cert, key = root / "cert.pem", root / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", str(key), "-out", str(cert), "-days", "1",
                        "-subj", "/CN=fixture.example", "-addext", "subjectAltName=DNS:fixture.example"],
                       check=True, capture_output=True, timeout=30)
        page = root / "dashboard" / "login"
        page.parent.mkdir()
        if response in ("default", "login"):
            page.write_text('<h1 class="login-form__title">Telegram Export Cleaner</h1>'
                            if response == "login" else "default")
        location = "proxy_pass http://127.0.0.1:1;" if response == "bad-gateway" else f"root {root};"
        config = root / "nginx.conf"
        config.write_text(f"pid {root}/nginx.pid; error_log {root}/error.log; events {{}} "
                          f"http {{ access_log off; server {{ listen 127.0.0.1:80; "
                          f"server_name fixture.example; return 301 https://fixture.example$request_uri; }} "
                          f"server {{ listen 127.0.0.1:443 ssl; "
                          f"server_name fixture.example; ssl_certificate {cert}; ssl_certificate_key {key}; "
                          f"location /dashboard/login {{ {location} }} }} }}")
        process = subprocess.Popen(["sudo", "-n", "nginx", "-c", str(config), "-g", "daemon off;"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
        deadline = time.monotonic() + 15
        while True:
            if process.poll() is not None:
                self.fail("nginx failed to start: " + process.stderr.read())
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", 443)) == 0:
                    return process, cert
            if time.monotonic() > deadline:
                subprocess.run(["sudo", "-n", "nginx", "-c", str(config), "-s", "stop"],
                               check=False, capture_output=True, timeout=15)
                self.fail("nginx did not start")
            time.sleep(0.05)

    def test_compose_clients_share_overridden_database_and_stream(self):
        root = LIBRARY.parent.parent
        for name, database in (("docker-compose.yml", "1"), ("docker-compose.prod.yml", "0")):
            with self.subTest(compose=name):
                config = subprocess.run(
                    ["docker", "compose", "--env-file", "/dev/null", "-f", str(root / name),
                     "config", "--format", "json"], capture_output=True, check=True, text=True, timeout=15,
                    env=os.environ | {"REDIS_DB": database, "STATS_STREAM_KEY": "fixture:events",
                        "REDIS_PASSWORD": "fixture", "JAVA_API_KEY": "fixture", "IMAGE_TAG": "ci",
                        "TELEGRAM_API_ID": "123", "TELEGRAM_API_HASH": "fixture",
                        "TELEGRAM_SESSION_STRING": "fixture", "TELEGRAM_BOT_TOKEN": "fixture"})
                services = json.loads(config.stdout)["services"]
                for service in ("java-bot", "export-worker" if database == "1" else "python-worker"):
                    env = services[service]["environment"]
                    self.assertEqual(env.get("REDIS_DB", "0"), database)
                    self.assertEqual(env.get("STATS_STREAM_KEY"), "fixture:events")

    def test_preflight_validates_candidate_without_replacing_previous_files(self):
        fixture = ComposeFixture(self)
        previous = (fixture.root / "docker-compose.prod.yml").read_bytes()
        result = fixture.run("candidate_compose config --format json")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((fixture.root / "docker-compose.prod.yml").read_bytes(), previous)
        self.assertEqual((fixture.root / ".env").read_text(), "IMAGE_TAG=previous\n")
        self.assertEqual(json.loads(result.stdout)["services"]["app"]["environment"]["RELEASE"], "candidate")

    def test_preflight_rejects_old_compose_and_does_not_mutate_previous_files(self):
        fixture = ComposeFixture(self)
        previous = (fixture.root / "docker-compose.prod.yml").read_bytes()
        result = fixture.run("deployment_compose_version_supported 2.39.3", preflight=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((fixture.root / "docker-compose.prod.yml").read_bytes(), previous)
        self.assertEqual((fixture.root / ".env").read_text(), "IMAGE_TAG=previous\n")

    def test_preflight_accepts_ubuntu_package_suffix(self):
        fixture = ComposeFixture(self)
        result = fixture.run("deployment_compose_version_supported 2.40.3+ds1-0ubuntu1~24.04.1")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_preflight_still_rejects_old_versions_and_prereleases(self):
        fixture = ComposeFixture(self)
        for version in ("2.39.3+ds1-0ubuntu1~24.04.1", "2.39.4-rc.1", "garbage"):
            with self.subTest(version=version):
                result = fixture.run('deployment_compose_version_supported "$VERSION"',
                                     extra_env={"VERSION": version})
                self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_worker_starts_through_compose_to_inject_env_secrets(self):
        fixture = ComposeFixture(self)
        self.assertNotIn("telegram-export-worker", docker("ps", "-a", "--format", "{{.Names}}"))
        result = fixture.run("""
            candidate_compose up --no-start --no-deps python-worker
            worker=$(docker inspect --format '{{.Id}}' telegram-export-worker)
            deployment_start_candidate_worker "$worker" candidate_compose
        """)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", "telegram-export-worker"), "running")
        environment = docker("exec", "telegram-export-worker", "printenv", "TAG")
        self.assertEqual(environment, "candidate")

    def test_worker_start_refuses_an_unexpected_container_id(self):
        fixture = ComposeFixture(self)
        self.assertNotIn("telegram-export-worker", docker("ps", "-a", "--format", "{{.Names}}"))
        result = fixture.run("""
            candidate_compose up --no-start --no-deps python-worker
            deployment_start_candidate_worker "$(printf '%064d' 1)" candidate_compose
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", "telegram-export-worker"), "created")

    def test_invalid_candidate_fails_quiet_validation_without_mutation(self):
        fixture = ComposeFixture(self, invalid_candidate=True)
        previous = (fixture.root / "docker-compose.prod.yml").read_bytes()
        result = fixture.run(":")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((fixture.root / "docker-compose.prod.yml").read_bytes(), previous)
        self.assertEqual((fixture.root / ".env").read_text(), "IMAGE_TAG=previous\n")

    def assert_compose_selection(self, fixture, result, release, tag):
        self.assertEqual(result.returncode, 0, result.stderr)
        config = json.loads(result.stdout)
        app = config["services"]["app"]
        self.assertEqual(app["environment"]["RELEASE"], release)
        self.assertEqual(app["environment"]["TAG"], tag)
        self.assertEqual(app["volumes"][0]["source"], str(fixture.root / "project-data"))
        self.assertEqual(config["name"], fixture.project)

    def test_rollback_uses_resolved_previous_config_env_and_project_directory(self):
        fixture = ComposeFixture(self, previous_link=True)
        result = fixture.run("IMAGE_TAG=rollback previous_compose config --format json")
        self.assert_compose_selection(fixture, result, "promoted-previous", "rollback")
        started = fixture.run("IMAGE_TAG=rollback previous_compose up -d --no-deps app")
        self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
        containers = docker("ps", "-q", "--filter", "label=com.docker.compose.project=" + fixture.project)
        self.assertEqual(docker("exec", containers, "printenv", "TAG"), "rollback")

    def test_legacy_previous_config_is_used_before_promotion(self):
        fixture = ComposeFixture(self)
        self.assert_compose_selection(fixture, fixture.run("previous_compose config --format json"),
                                      "previous", "previous")

    def test_candidate_compose_uses_candidate_files_but_root_project_directory(self):
        fixture = ComposeFixture(self)
        self.assert_compose_selection(fixture, fixture.run("candidate_compose config --format json"),
                                      "candidate", "candidate")

    def test_promoted_candidate_is_the_previous_configuration_on_next_release(self):
        fixture = ComposeFixture(self, previous_link=True)
        result = fixture.run("""
            deployment_promote
            test -L "$DEPLOY_ROOT/.production-current"
            deployment_preflight
            IMAGE_TAG=rollback previous_compose config --format json
        """)
        self.assert_compose_selection(fixture, result, "candidate", "rollback")
        self.assertEqual((fixture.root / ".env").read_text(), "IMAGE_TAG=previous\n")

    def test_unavailable_image_ids_cannot_be_mistaken_for_first_install(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        block = workflow.split("            # Only a successful inventory can establish that this is a first install.\n", 1)[1]
        block = textwrap.dedent(block.split("            rollback() {", 1)[0])
        inventory_line = "inventory=$(docker ps -a --format '{{.Names}}') || exit 1"
        for mode in ("first", "existing", "both-inspects-fail", "no-inventory"):
            with self.subTest(mode=mode):
                fixture = ComposeFixture(self)
                java_tag = fixture.project + "-java:rollback"
                worker_tag = fixture.project + "-worker:rollback"
                image = docker("image", "inspect", "--format", "{{.Id}}", "python:3.11-slim")
                self.addCleanup(self.remove_owned_tag, java_tag, image)
                self.addCleanup(self.remove_owned_tag, worker_tag, image)
                environment = {"JAVA_IMG": java_tag.removesuffix(":rollback"),
                               "WORKER_IMG": worker_tag.removesuffix(":rollback")}
                if mode in ("existing", "both-inspects-fail"):
                    names = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
                    self.assertFalse({"telegram-export-java-bot", "telegram-export-worker"} & set(names))
                    started = fixture.run("candidate_compose up -d --no-deps java-bot python-worker")
                    self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
                script = block
                if mode == "both-inspects-fail":
                    inventory = docker("ps", "-a", "--format", "{{.Names}}")
                    owned = docker("ps", "-aq", "--filter",
                                   "label=com.docker.compose.project=" + fixture.project).splitlines()
                    self.assertEqual(len(owned), 2)
                    docker("rm", "-f", *owned)
                    environment["SAVED_INVENTORY"] = inventory
                    script = script.replace(inventory_line, 'inventory=$SAVED_INVENTORY', 1)
                if mode == "no-inventory":
                    environment["DOCKER_HOST"] = "unix://" + str(fixture.root / "absent.sock")
                result = fixture.run(script + "\necho ready-to-switch", extra_env=environment)
                self.assertEqual("ready-to-switch" in result.stdout, mode in ("first", "existing"),
                                 result.stdout + result.stderr)
                fixture.cleanup()

    @staticmethod
    def remove_owned_tag(tag, image):
        result = subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}}", tag],
                                capture_output=True, text=True)
        if result.returncode == 0 and result.stdout.strip() == image:
            subprocess.run(["docker", "image", "rm", tag], check=True, stdout=subprocess.DEVNULL)

    def test_previous_image_checkpoint_checks_service_image_id(self):
        fixture = ComposeFixture(self)
        image = docker("image", "inspect", "--format", "{{.Id}}", "python:3.11-slim")
        result = fixture.run('previous_image_matches java-bot "$IMAGE"', extra_env={"IMAGE": image})
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_previous_image_checkpoint_rejects_mismatched_running_image(self):
        fixture = ComposeFixture(self)
        image = docker("image", "inspect", "--format", "{{.Id}}", "redis:7-alpine")
        result = fixture.run('previous_image_matches java-bot "$IMAGE"', extra_env={"IMAGE": image})
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
