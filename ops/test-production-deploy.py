#!/usr/bin/env python3
"""Offline regression tests for production compose selection and preflight."""
import json
import os
import sqlite3
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


LIBRARY = Path(__file__).with_name("production-compose.sh")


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
    docker("pull", "python:3.11-slim")
    subprocess.run(["docker", "build", "-t", "cache-check:ci", "-f", "-", "export-worker"],
                   input="FROM python:3.11-slim\nWORKDIR /app\nCOPY cache_schema.py message_cache.py ./\n",
                   text=True, check=True, timeout=120)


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
                docker create --network none --name "$name" "$CACHE_IMAGE" sleep 60 ;;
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
                try:
                    for name in names:
                        docker("create", "--name", name, "--network", "none", "python:3.11-slim", "sleep", "60")
                    result = subprocess.run(["bash", "-c", script], text=True, capture_output=True, timeout=45,
                                            env=os.environ | dict(LIBRARY=str(LIBRARY), CASE=case, DEPLOY_ROOT=root))
                finally:
                    for name in names:
                        docker("rm", "-f", name)
                    if case in ("changed-java", "changed-worker"):
                        docker("rm", "-f", names[case == "changed-worker"] + "-old")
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
            result = subprocess.run(["bash", "-ec", f"""
                source {LIBRARY.with_name("cache-deploy.sh")}
                CACHE_VOLUME={volume}
                cache_time_left() {{ [[ $1 == 180 ]]; }}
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
            docker("rename", container, "normal")
            self.assertEqual(subprocess.run(command, env=env).returncode, 0)
        finally:
            docker("rm", "-f", container)


class ProductionComposeTests(unittest.TestCase):
    def run_function(self, function, *, version="2.39.4", fail_candidate=False,
                     previous_link=False):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "deploy"
            candidate = root / ".candidate"
            old = root / "releases" / "old"
            candidate.mkdir(parents=True)
            old.mkdir(parents=True)
            (root / "releases").mkdir(exist_ok=True)
            (root / "docker-compose.prod.yml").write_text("previous-compose\n")
            (root / ".env").write_text("IMAGE_TAG=previous\n")
            (candidate / "docker-compose.prod.yml").write_text("candidate-compose\n")
            (candidate / ".env").write_text("IMAGE_TAG=candidate\n")
            if previous_link:
                (root / ".production-current").symlink_to(old, target_is_directory=True)
                (old / "docker-compose.prod.yml").write_text("promoted-previous-compose\n")
                (old / ".env").write_text("IMAGE_TAG=promoted-previous\n")

            trace = Path(tmp) / "docker.log"
            fake = Path(tmp) / "docker"
            fake.write_text(textwrap.dedent(r"""\
                #!/usr/bin/env bash
                env_file=""
                args=("$@")
                for ((i=0; i<${#args[@]}; i++)); do
                  if [[ "${args[i]}" == --env-file ]]; then env_file="${args[i+1]}"; fi
                done
                file_env=""
                [[ -z "$env_file" ]] || file_env=$(cat "$env_file")
                printf 'IMAGE_TAG=%s FILE_ENV=%s %s\n' "${IMAGE_TAG:-}" "$file_env" "$*" >> "$DOCKER_TRACE"
                if [[ "$1 $2" == "compose version" ]]; then
                  echo "v${FAKE_COMPOSE_VERSION}"
                  exit 0
                fi
                if [[ "$*" == *"config"* ]]; then
                  if [[ "$*" == *".candidate/docker-compose.prod.yml"* && "$FAKE_FAIL_CANDIDATE" == 1 ]]; then
                    echo 'candidate invalid' >&2
                    exit 1
                  fi
                  if [[ "$*" == *"--format json"* ]]; then
                    echo '{"services":{"java-bot":{"image":"example:old"},"python-worker":{"image":"example:old"},"redis":{"image":"redis:7"}}}'
                  fi
                fi
                if [[ "$1" == "inspect" && "$*" == *"{{.Id}}"* ]]; then
                  printf '%064d\n' 0
                  exit 0
                fi
                if [[ "$1 $2" == "image inspect" ]]; then
                  echo 'sha256:expected'
                  exit 0
                fi
                exit 0
            """).removeprefix("\\\n"))
            fake.chmod(0o755)
            script = textwrap.dedent(f"""\
                set -e
                source {str(LIBRARY)!r}
                source {str(LIBRARY.with_name("cache-deploy.sh"))!r}
                export DEPLOY_ROOT={str(root)!r}
                export DEPLOY_CANDIDATE={str(candidate)!r}
                deployment_preflight
                {function}
            """)
            env = os.environ | {
                "PATH": f"{tmp}:{os.environ['PATH']}",
                "DOCKER_TRACE": str(trace),
                "FAKE_COMPOSE_VERSION": version,
                "FAKE_FAIL_CANDIDATE": "1" if fail_candidate else "0",
            }
            result = subprocess.run(["bash", "-c", script], cwd=tmp, env=env,
                                    text=True, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, timeout=5)
            files = {
                "root_compose": (root / "docker-compose.prod.yml").read_text(),
                "root_env": (root / ".env").read_text(),
            }
            return result, trace.read_text().splitlines() if trace.exists() else [], files

    def test_named_connection_guard_fails_closed_and_allows_compatible_images(self):
        import sqlite3
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "dashboard.db"
            def check(mode, image_ok=True):
                script = r"""
                    source "$LIBRARY"
                    docker() { [[ $IMAGE_OK == 1 ]]; }
                    deployment_check_java_compatibility "$DB" example:image
                """
                return subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                    env={**os.environ, "LIBRARY": str(LIBRARY), "DB": str(db),
                         "IMAGE_OK": str(int(image_ok)), "REQUIRE_DASHBOARD_DB": mode}).returncode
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
                    docker() { [[ "${!#}" != *"$MISSING"* ]]; }
                    deployment_check_java_compatibility "$DB" example:image
                """
                result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                    env={**os.environ, "LIBRARY": str(LIBRARY), "DB": str(db), "MISSING": missing})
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
        import sqlite3
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        block = workflow.split("            rollback() {", 1)[1].split("            # If pull/up fails", 1)[0]
        block = "rollback() {" + textwrap.dedent(block)
        with tempfile.TemporaryDirectory() as tmp:
            dashboard = Path(tmp) / "dashboard"
            dashboard.mkdir()
            db = dashboard / "dashboard.db"
            with sqlite3.connect(db) as conn:
                conn.execute("CREATE TABLE DATABASECHANGELOG (ID TEXT, AUTHOR TEXT, FILENAME TEXT)")
                conn.execute("INSERT INTO DATABASECHANGELOG VALUES (?, ?, ?)",
                             ("named-connections", "app", "db/changelog/ai-analysis.sql"))
            previous = Path(tmp) / "old"
            previous.mkdir()
            (previous / ".env").write_text("AI_MASTER_KEY='old-key'\n")
            for supported, stop_ok, key in ((False, True, "old-key"), (True, True, "old-key"),
                                             (True, False, "old-key"), (True, True, "rotated-key")):
                (Path(tmp) / ".env").write_text(f"AI_MASTER_KEY='{key}'\n")
                with self.subTest(supported=supported, stop_ok=stop_ok):
                    script = r"""
                        source "$LIBRARY"
                        candidate_compose() { echo stop-java; [[ $STOP_OK == 1 ]]; }
                        previous_compose() { echo start-previous; }
                        docker() { [[ $SUPPORTED == 1 ]]; }
                    """ + block + "\nrollback"
                    result = subprocess.run(["bash", "-c", script], capture_output=True, text=True,
                        env={**os.environ, "LIBRARY": str(LIBRARY), "HOST_DATA_PATH": tmp,
                             "DEPLOY_CANDIDATE": tmp, "DEPLOY_PREVIOUS": str(previous),
                             "PREV_JAVA_ID": "old", "PREV_WORKER_ID": "old-worker",
                             "CANDIDATE_WORKER_MAY_HAVE_RUN": "0", "REQUIRE_DASHBOARD_DB": "1",
                             "SUPPORTED": str(int(supported)), "STOP_OK": str(int(stop_ok))})
                    allowed = supported and stop_ok and key == 'old-key'
                    self.assertEqual(result.returncode == 0, allowed, result.stdout)
                    self.assertIn("stop-java", result.stdout)
                    self.assertEqual("start-previous" in result.stdout, allowed, result.stdout)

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
        switch = switch.split('            HEALTH_OK=""', 1)[0]
        for signal in ("HUP", "INT", "TERM"):
            with self.subTest(signal=signal):
                result, _, _ = self.run_function('''
                RELEASE_GUARD_HANDOFF=$(mktemp)
                RELEASE_GUARD=true
                candidate_compose() { echo removed-worker; }
                rollback() { echo restored-checkpoint; }
                ''' + textwrap.dedent(switch) + '\nkill -' + signal + ' $$')
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("removed-worker", result.stdout)
                self.assertEqual(result.stdout.count("restored-checkpoint"), 1, result.stdout)

    def test_recovery_must_finish_before_compose_can_remove_the_worker(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        switch = workflow.split("            RELEASE_GUARD_HANDOFF=$(mktemp)", 1)[1]
        switch = textwrap.dedent(switch.split("            # ── Post-deploy smoke test", 1)[0])
        for status in ("true", "false"):
            script = """
                RELEASE_GUARD_HANDOFF=$(mktemp)
                RELEASE_GUARD=true
                CACHE_RECOVERY_WORKER=unstarted CACHE_RECOVERY_IMAGE=old
                CACHE_MODE=pending CACHE_START_BLOCKED=1
                deployment_cache_migrate() {
                    [[ $CANDIDATE_WORKER_ID == unstarted && $1 == old ]] || return 1
                    echo recovering
                    CACHE_COPY_START=1
                    "$OUTCOME"
                }
                candidate_compose() {
                    echo removed-worker
                    [[ ! -v CACHE_COPY_START ]] || exit 98
                    [[ $CACHE_MODE == incremental && $CACHE_START_BLOCKED == 0 ]] || exit 99
                }
                rollback() {
                    if [[ $CACHE_START_BLOCKED == 0 ]]; then echo restored; else echo blocked; fi
                }
            """
            result, _, _ = self.run_function("OUTCOME=" + status + "\n" + script + switch + "\nexit 42")
            expected = ["recovering", "removed-worker", "restored"] if status == "true" else [
                "recovering", "FAIL: interrupted cache cutover unresolved", "blocked"]
            self.assertEqual(result.stdout.strip().splitlines(), expected, result.stderr)
            self.assertEqual(result.returncode, 42 if status == "true" else 1)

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
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for name in ("dashboard", "cache"):
                (root / name).mkdir()
            for mode in ("first", "match", "dashboard", "cache", "unavailable", "unknown"):
                with self.subTest(mode=mode):
                    script = r"""
                        source "$LIBRARY"
                        docker() {
                            if [[ $1 == ps ]]; then
                                [[ $MODE != unavailable ]] || return 1
                                [[ $MODE == first ]] || printf '%s\n' telegram-export-java-bot telegram-export-worker
                                return 0
                            fi
                            [[ $1 == inspect && $MODE != unknown ]] || return 1
                            if [[ "$*" == *Config.Env* ]]; then
                                echo DASHBOARD_DB_PATH=/data/stats/dashboard.db
                                return 0
                            fi
                            case "$*" in
                                *telegram-export-java-bot*) name=dashboard ;;
                                *telegram-export-worker*) name=cache ;;
                                *) return 1 ;;
                            esac
                            if [[ $MODE == "$name" ]]; then echo "/other/$name"; else echo "$BASE/$name"; fi
                        }
                        unset REQUIRE_DASHBOARD_DB
                        deployment_check_data_mounts "$BASE"
                        if [[ $MODE == first ]]; then
                            [[ $REQUIRE_DASHBOARD_DB == 0 ]]
                        else
                            [[ $REQUIRE_DASHBOARD_DB == 1 ]]
                        fi
                    """
                    result = subprocess.run(["bash", "-ec", script], capture_output=True, text=True,
                                            env={**os.environ, "LIBRARY": str(LIBRARY),
                                                 "MODE": mode, "BASE": tmp})
                    self.assertEqual(result.returncode == 0, mode in ("first", "match"), result.stderr)
        self.assertLess(workflow.index('deployment_check_data_mounts "$HOST_DATA_PATH"'),
                        workflow.index('TELEGRAM_CLEANER_BASE="$HOST_DATA_PATH" "$BACKUP_SCRIPT"'))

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
        for candidate, remote, allowed in (("a", "b", False), ("a", "a", True), ("a", "", False)):
            with self.subTest(candidate=candidate, remote=remote):
                result, _, _ = self.run_function(f'''
                    git() {{ echo "{remote*40} refs/heads/main"; }}
                    deployment_require_head "{candidate*40}"
                    echo mutated
                ''')
                self.assertEqual("mutated" in result.stdout, allowed, result.stdout)

    def test_redirect_cannot_mask_a_broken_https_dashboard(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        smoke = workflow.split('            case "$DOMAIN" in', 1)[1]
        smoke = 'case "$DOMAIN" in' + smoke.split('            echo "=== END TRAEFIK DIAGNOSTICS', 1)[0]
        for status, body, valid in (("404", "", False), ("502", "", False), ("200", "default", False),
                                    ("200", '<h1 class="login-form__title">Telegram Export Cleaner</h1>', True)):
            with self.subTest(status=status, body=body):
                stub = '''
                    DOMAIN=fixture.example
                    rollback() { echo rollback; }
                    sleep() { :; }
                    curl() {
                        if [[ "$*" != *"https://fixture.example/dashboard/login"* ]]; then echo 301; return; fi
                        [[ "$*" == *"--resolve fixture.example:443:127.0.0.1"* ]] || return 1
                        while (( $# )); do
                            if [[ "$1" == "-o" ]]; then echo "$BODY" > "$2"; break; fi
                            shift
                        done
                        echo "$STATUS"
                    }
                '''
                result, _, _ = self.run_function(
                    f"STATUS={status}\nBODY='{body}'\n" + stub + smoke + "\necho start-worker")
                self.assertEqual("start-worker" in result.stdout, valid, result.stdout)
                self.assertEqual("rollback" in result.stdout, not valid, result.stdout)

    def test_compose_clients_share_overridden_database_and_stream(self):
        import json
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
        result, calls, files = self.run_function(":")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(files["root_compose"], "previous-compose\n")
        self.assertEqual(files["root_env"], "IMAGE_TAG=previous\n")
        self.assertTrue(any(".candidate/docker-compose.prod.yml" in call and "config" in call
                            for call in calls))

    def test_preflight_rejects_old_compose_and_does_not_mutate_previous_files(self):
        result, _, files = self.run_function(":", version="2.39.3")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(files["root_compose"], "previous-compose\n")
        self.assertEqual(files["root_env"], "IMAGE_TAG=previous\n")

    def test_preflight_accepts_ubuntu_package_suffix(self):
        result, calls, _ = self.run_function(":", version="2.40.3+ds1-0ubuntu1~24.04.1")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertTrue(any("config --quiet" in call for call in calls))

    def test_preflight_still_rejects_old_versions_and_prereleases(self):
        for version in ("2.39.3+ds1-0ubuntu1~24.04.1", "2.39.4-rc.1", "garbage"):
            with self.subTest(version=version):
                result, calls, _ = self.run_function(":", version=version)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Docker Compose 2.39.4 or newer is required", result.stdout)
                self.assertFalse(any("config --quiet" in call for call in calls))

    def test_worker_starts_through_compose_to_inject_env_secrets(self):
        result, calls, _ = self.run_function(
            f"deployment_start_candidate_worker {'0' * 64} candidate_compose")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertTrue(any(" start python-worker" in call for call in calls))
        self.assertFalse(any(call.split()[-2:] == ["start", "0" * 64] for call in calls))

    def test_worker_start_refuses_an_unexpected_container_id(self):
        result, calls, _ = self.run_function(
            f"deployment_start_candidate_worker {'1' * 64} candidate_compose")
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any(" start python-worker" in call for call in calls))

    def test_invalid_candidate_fails_quiet_validation_without_mutation(self):
        result, _, files = self.run_function(":", fail_candidate=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(files["root_compose"], "previous-compose\n")
        self.assertEqual(files["root_env"], "IMAGE_TAG=previous\n")

    def test_rollback_uses_resolved_previous_config_env_and_project_directory(self):
        result, calls, _ = self.run_function(
            'IMAGE_TAG=rollback previous_compose up -d --no-deps app', previous_link=True)
        self.assertEqual(result.returncode, 0, result.stdout)
        invocation = next(call for call in calls if " up " in f" {call} ")
        self.assertIn("--project-directory", invocation)
        self.assertIn("/deploy", invocation)
        self.assertIn("/releases/old/docker-compose.prod.yml", invocation)
        self.assertIn("/releases/old/.env", invocation)
        self.assertIn("FILE_ENV=IMAGE_TAG=promoted-previous", invocation)
        self.assertIn("IMAGE_TAG=rollback", invocation)

    def test_legacy_previous_config_is_used_before_promotion(self):
        result, calls, _ = self.run_function("previous_compose config -q")
        self.assertEqual(result.returncode, 0, result.stdout)
        invocation = next(call for call in calls if "config -q" in call)
        self.assertIn("docker-compose.prod.yml", invocation)
        self.assertNotIn(".candidate", invocation)
        self.assertIn("/docker-compose.prod.yml", invocation)
        self.assertIn("/.env", invocation)
        self.assertIn("FILE_ENV=IMAGE_TAG=previous", invocation)

    def test_candidate_compose_uses_candidate_files_but_root_project_directory(self):
        result, calls, _ = self.run_function("candidate_compose config -q")
        self.assertEqual(result.returncode, 0, result.stdout)
        invocation = next(call for call in calls if "config -q" in call)
        self.assertIn(".candidate/docker-compose.prod.yml", invocation)
        self.assertIn("--project-directory", invocation)
        self.assertIn("/deploy", invocation)
        self.assertIn("/.candidate/docker-compose.prod.yml", invocation)
        self.assertIn("/.candidate/.env", invocation)
        self.assertIn("FILE_ENV=IMAGE_TAG=candidate", invocation)

    def test_promoted_candidate_is_the_previous_configuration_on_next_release(self):
        result, calls, files = self.run_function("""
            deployment_promote
            test -L "$DEPLOY_ROOT/.production-current"
            deployment_preflight
            IMAGE_TAG=rollback previous_compose up -d app
        """, previous_link=True)
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(files["root_env"], "IMAGE_TAG=previous\n")
        invocation = next(call for call in calls if " up " in f" {call} ")
        self.assertIn(".candidate/docker-compose.prod.yml", invocation)
        self.assertIn("FILE_ENV=IMAGE_TAG=candidate", invocation)
        self.assertIn("IMAGE_TAG=rollback", invocation)

    def test_unavailable_image_ids_cannot_be_mistaken_for_first_install(self):
        workflow = (LIBRARY.parent.parent / ".github/workflows/build.yml").read_text()
        block = workflow.split('FAIL: IMAGE_TAG', 1)[1].split('            fi\n', 1)[1]
        block = textwrap.dedent(block.split('            rollback() {', 1)[0])
        for mode in ("first", "existing", "both-inspects-fail", "no-inventory"):
            with self.subTest(mode=mode):
                result, _, _ = self.run_function("MODE=" + mode + """
                    JAVA_IMG=java
                    WORKER_IMG=worker
                    docker() {
                        case "$1" in
                          ps)
                            [[ $MODE != no-inventory ]] || return 1
                            [[ $MODE == first ]] || printf '%s\n' telegram-export-java-bot telegram-export-worker
                            ;;
                          inspect)
                            [[ $MODE == existing ]] || return 1
                            echo sha256:expected ;;
                          tag) return 0 ;;
                          *) command docker "$@" ;;
                        esac
                    }
                """ + block + '\necho ready-to-switch')
                self.assertEqual('ready-to-switch' in result.stdout, mode in ('first', 'existing'), result.stdout)

    def test_previous_image_checkpoint_checks_service_image_id(self):
        result, calls, _ = self.run_function(
            "previous_image_matches java-bot sha256:expected")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertTrue(any("config --format json" in call and "docker-compose.prod.yml" in call
                            for call in calls))
        self.assertTrue(any("image inspect" in call and "example:old" in call
                            for call in calls))

    def test_previous_image_checkpoint_rejects_mismatched_running_image(self):
        result, _, _ = self.run_function(
            "previous_image_matches java-bot sha256:different")
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
