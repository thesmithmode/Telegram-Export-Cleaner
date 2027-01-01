#!/usr/bin/env python3
"""Exercise release guard failures and the live Docker/Redis stop sequence."""
import os
import shutil
import subprocess
import tempfile
import textwrap
import time
import unittest
import uuid
from pathlib import Path

SCRIPT = Path(__file__).with_name("release-queue-guard.sh")


class ReleaseQueueGuardTests(unittest.TestCase):
    def guard_env(self, tmp, log, stack, snapshots, overrides):
        return os.environ | {
            "PATH": f"{tmp}:{os.environ['PATH']}",
            "FAKE_LOG": str(log),
            "FAKE_STACK": stack,
            "FAKE_SNAPSHOTS": snapshots,
            "DRAIN_TIMEOUT_SECONDS": "0",
        } | overrides

    def run_guard(self, snapshots, *, stack="full", **overrides):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "calls"
            fake = Path(tmp) / "docker"
            fake.write_text(textwrap.dedent(r"""\
                #!/usr/bin/env bash
                case "$1" in
                  ps)
                    case "$FAKE_STACK" in
                      absent) exit 0 ;;
                      partial) echo "telegram-export-java-bot old-java"; exit 0 ;;
                      failed) exit 1 ;;
                    esac
                    echo "telegram-export-java-bot old-java"
                    echo "telegram-export-worker ${FAKE_WORKER:-old-worker}"
                    echo "telegram-export-redis old-redis"
                    ;;
                  inspect)
                    case "$3" in
                      '{{.State.Status}}') echo "${FAKE_STATUS:-running}" ;;
                      '{{.State.Status}} {{.State.StartedAt}}') echo "created ${FAKE_STARTED:-0001-01-01T00:00:00Z}" ;;
                      *telegram-cleaner_internal*)
                        if [[ "${FAKE_NETWORK:-default}" == default ]]; then echo "running 172.24.0.5"; else echo running; fi
                        ;;
                      *NetworkSettings*)
                        case "${FAKE_NETWORK:-default}:${4}" in
                          unrelated:old-redis) echo 'redis-net|172.25.0.2|' ;;
                          current-docker:old-worker) echo 'shared-net|172.24.0.5|invalid IP' ;;
                          current-docker:old-redis) echo 'shared-net|172.24.0.2|invalid IP' ;;
                          malformed:old-worker) echo 'shared-net|172.24.0.5|unparseable' ;;
                          dual:old-worker) echo 'shared-net|172.24.0.5|fd00::5' ;;
                          dual:old-redis) echo 'shared-net|172.24.0.2|fd00::2' ;;
                          *:old-worker) echo 'shared-net|172.24.0.5|' ;;
                          *:old-redis) echo 'shared-net|172.24.0.2|' ;;
                          *) exit 99 ;;
                        esac
                        ;;
                      *) exit 99 ;;
                    esac
                    ;;
                  exec)
                    [[ "$2 $3 $4 $6" == 'telegram-export-redis sh -c sh' ]] || exit 99
                    [[ "$5" == *'/run/secrets/REDIS_PASSWORD'* ]] || exit 99
                    shift 6
                    case "$1" in
                      INFO)
                        echo "redis-info" >> "$FAKE_LOG"
                        printf 'run_id:0123456789abcdef0123456789abcdef01234567\r\n'
                        ;;
                      EVAL_RO)
                        echo "snapshot" >> "$FAKE_LOG"
                        [[ "${FAKE_REDIS_ERROR:-}" != true ]] || { echo 'NOPERM'; exit 1; }
                        IFS=, read -ra values <<< "$FAKE_SNAPSHOTS"
                        n=0
                        if [[ -f "$FAKE_LOG.count" ]]; then n=$(cat "$FAKE_LOG.count"); fi
                        (( n < ${#values[@]} )) || n=$((${#values[@]} - 1))
                        echo "$((n + 1))" > "$FAKE_LOG.count"
                        echo "${values[$n]}"
                        ;;
                      CLIENT)
                        echo "$*" >> "$FAKE_LOG"
                        case "$2" in
                          PAUSE)
                            [[ "${FAKE_PAUSE_ERROR:-}" != true ]] || { echo 'NOPERM'; exit 1; }
                            echo OK ;;
                          UNPAUSE)
                            [[ "${FAKE_UNPAUSE_ERROR:-}" != true ]] || exit 1
                            echo OK ;;
                          LIST)
                            case "${FAKE_OLD_CLIENT:-}" in
                              true) echo 'id=123 addr=172.24.0.5:45361 cmd=blmove' ;;
                              ipv6) echo 'id=123 addr=[fd00:0:0:0:0:0:0:5]:45361 cmd=blmove' ;;
                              mapped) echo 'id=123 addr=[::ffff:172.24.0.5]:45361 cmd=blmove' ;;
                              absent) printf '%s\n' 'id=123 addr=172.24.0.55:45361 cmd=blmove' \
                                                    'id=124 addr=/tmp/redis.sock:0 cmd=client|list' ;;
                            esac ;;
                        esac
                        ;;
                    esac
                    ;;
                  stop)
                    echo "$*" >> "$FAKE_LOG"
                    [[ "${FAKE_STOP_ERROR:-}" != true ]] || exit 1
                    ;;
                  start) echo "$*" >> "$FAKE_LOG" ;;
                  *) exit 99 ;;
                esac
            """.removeprefix("\\\n")))
            fake.chmod(0o755)
            env = self.guard_env(tmp, log, stack, snapshots, overrides)
            result = subprocess.run([str(SCRIPT)], env=env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=5)
            return result, log.read_text().splitlines() if log.exists() else []

    def test_only_exact_never_started_recovery_worker_can_pass_the_fence(self):
        worker = "c" * 64
        env = dict(FAKE_WORKER=worker, FAKE_STATUS="created", CACHE_RECOVERY_WORKER=worker)
        result, calls = self.run_guard("idle", **env)
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(calls, ["redis-info", "snapshot", "CLIENT PAUSE 20000 WRITE",
                                 "snapshot", "snapshot", "CLIENT UNPAUSE"])
        for override in (dict(CACHE_RECOVERY_WORKER=""), dict(FAKE_WORKER="d" * 64),
                         dict(FAKE_STATUS="running"), dict(FAKE_STARTED="2026-01-01T00:00:00Z"),
                         dict(FAKE_SNAPSHOTS="idle,idle,busy")):
            result, calls = self.run_guard("idle", **(env | override))
            self.assertNotEqual(result.returncode, 0, override)
            self.assertFalse(any(call.startswith(("start", "stop")) for call in calls))
            if "CLIENT PAUSE 20000 WRITE" in calls:
                self.assertEqual(calls[-1], "CLIENT UNPAUSE")

    def test_idle_only_stops_worker_inside_write_fence(self):
        result, calls = self.run_guard("idle")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(calls, [
            "redis-info", "snapshot", "CLIENT PAUSE 20000 WRITE", "snapshot",
            "stop --time 6 old-worker", "CLIENT LIST TYPE NORMAL", "snapshot", "CLIENT UNPAUSE",
        ])

    def test_ordinary_legacy_inflight_drains_while_java_remains_alive(self):
        result, calls = self.run_guard("busy,idle,idle,idle", DRAIN_TIMEOUT_SECONDS="3")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(calls[:4], ["redis-info", "snapshot", "snapshot", "CLIENT PAUSE 20000 WRITE"])
        self.assertNotIn("old-java", "\n".join(calls))

    def test_ambiguous_or_potentially_sent_at_deadline_leaves_services_untouched(self):
        result, calls = self.run_guard("busy")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["redis-info", "snapshot"])

    def test_raced_task_aborts_without_stopping_either_service(self):
        result, calls = self.run_guard("idle,busy")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["redis-info", "snapshot", "CLIENT PAUSE 20000 WRITE",
                                 "snapshot", "CLIENT UNPAUSE"])

    def test_post_stop_uncertainty_never_restarts_legacy_consumer(self):
        for snapshots, options in [
            ("idle,idle,busy", {}),
            ("idle", {"FAKE_OLD_CLIENT": "true"}),
            ("idle", {"FAKE_STOP_ERROR": "true"}),
        ]:
            with self.subTest(snapshots=snapshots, options=options):
                result, calls = self.run_guard(snapshots, **options)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("stop --time 6 old-worker", calls)
                self.assertNotIn("start old-worker", calls)
                self.assertEqual(calls[-1], "CLIENT UNPAUSE")

    def test_known_idle_abort_resumes_exact_previous_worker(self):
        result, calls = self.run_guard("idle", FAKE_UNPAUSE_ERROR="true")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls[-1], "start old-worker")

    def test_acl_errors_and_uncertain_snapshot_fail_closed(self):
        for snapshots, options in [
            ("idle", {"FAKE_REDIS_ERROR": "true"}),
            ("idle", {"FAKE_PAUSE_ERROR": "true"}),
            ("unknown", {}),
        ]:
            with self.subTest(snapshots=snapshots, options=options):
                result, calls = self.run_guard(snapshots, **options)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("stop --time 6 old-worker", calls)
                self.assertNotIn("NOPERM", result.stdout)

    def test_first_install_only_when_inventory_succeeded_and_all_absent(self):
        for stack, expected in [("absent", 0), ("partial", 1), ("failed", 1)]:
            with self.subTest(stack=stack):
                result, calls = self.run_guard("", stack=stack)
                self.assertEqual(result.returncode, expected, result.stdout)
                self.assertFalse(calls)

    def test_legacy_network_name_and_ipv6_do_not_block_verified_rollout(self):
        for network in ("legacy", "dual"):
            with self.subTest(network=network):
                result, calls = self.run_guard("idle", FAKE_NETWORK=network, FAKE_OLD_CLIENT="absent")
                self.assertEqual(result.returncode, 0, result.stdout)
                self.assertIn("stop --time 6 old-worker", calls)

    def test_protects_old_worker_connections_even_when_redis_reformats_address(self):
        for addr in ("ipv6", "mapped"):
            with self.subTest(addr=addr):
                result, calls = self.run_guard("idle", FAKE_NETWORK="dual", FAKE_OLD_CLIENT=addr)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("a previous worker connection is still present", result.stdout)
                self.assertIn("stop --time 6 old-worker", calls)
                self.assertNotIn("start old-worker", calls)

    def test_docker_invalid_ip_placeholder_means_no_second_address(self):
        result, calls = self.run_guard("idle", FAKE_NETWORK="current-docker")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn("stop --time 6 old-worker", calls)

    def test_unrelated_or_malformed_network_leaves_previous_worker_running(self):
        for network in ("unrelated", "malformed"):
            with self.subTest(network=network):
                result, calls = self.run_guard("idle", FAKE_NETWORK=network)
                self.assertNotEqual(result.returncode, 0)
                self.assertNotIn("stop --time 6 old-worker", calls)

    def test_refuses_unbounded_wait(self):
        result, calls = self.run_guard("", DRAIN_TIMEOUT_SECONDS="1800")
        self.assertEqual(result.returncode, 2)
        self.assertFalse(calls)


class WorkerStartupRollbackTests(unittest.TestCase):
    def startup_script(self):
        # Exercise both workflow blocks with the real guard and a Docker stub.
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        rollback = workflow.split("            rollback() {\n", 1)[1].split("\n            }", 1)[0]
        launch = workflow.split('            echo "Запускаем python-worker..."\n', 1)[1]
        launch = launch.split('            WORKER_OK=""', 1)[0]
        compose_helpers = SCRIPT.parent / "production-compose.sh"
        return (
            "DEPLOY_ROOT=$HOST_DATA_PATH\n"
            "DEPLOY_CANDIDATE=$DEPLOY_ROOT\n"
            "DEPLOY_PREVIOUS=$DEPLOY_ROOT\n"
            f"source {str(compose_helpers)!r}\n"
            f"source {str(SCRIPT.parent / 'cache-deploy.sh')!r}\n"
            'deployment_cache_migrate() { [[ "$SCENARIO" != uncertain ]]; }\n'
            "rollback() {\n" + textwrap.dedent(rollback) + "\n}\n" + textwrap.dedent(launch)
        )

    def run_startup(self, scenario):
        command = self.startup_script()
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            (folder / ".env").write_text('AI_MASTER_KEY=""\n')
            trace = folder / "docker-calls"
            fake = folder / "docker"
            fake.write_text(textwrap.dedent(r"""
                #!/usr/bin/env bash
                case "$1" in
                  compose)
                    if [[ " $* " == *" stop java-bot python-worker " ]]; then
                      echo "stop java" >> "$TRACE"
                      [[ "$SCENARIO" != stop-failed ]] || exit 1
                      exit 0
                    fi
                    if [[ "${IMAGE_TAG:-new}" == rollback ]]; then
                      echo "restore old images" >> "$TRACE"
                      exit 0
                    fi
                    if [[ " $* " == *" --no-start "* && "$SCENARIO" != missing ]]; then
                      echo "create candidate" >> "$TRACE"
                      exit 0
                    fi
                    if [[ " $* " == *" start python-worker " ]]; then
                      echo "start candidate" >> "$TRACE"
                      [[ "$SCENARIO" == started ]] && exit 0 || exit 1
                    fi
                    exit 1
                    ;;
                  ps)
                    printf '%s\n' 'telegram-export-java-bot candidate-java' 'telegram-export-redis existing-redis'
                    [[ "$SCENARIO" == missing ]] || printf 'telegram-export-worker %s\n' "$FIXTURE_ID"
                    ;;
                  inspect)
                    if [[ "$2" == --format=* ]]; then format="${2#--format=}"; target="$3";
                    else format="$3"; target="$4"; fi
                    case "$format" in
                      '{{.Id}} {{.Image}} {{.State.Status}} {{.State.StartedAt}}')
                        echo "$FIXTURE_ID $CACHE_IMAGE created 0001-01-01T00:00:00Z" ;;
                      '{{.Id}}') printf '%s\n' "$FIXTURE_ID" ;;
                      '{{.State.Status}}')
                        if [[ "$SCENARIO" == exited-busy ]]; then echo exited; else echo created; fi ;;
                      '{{.State.Status}} {{.State.StartedAt}}')
                        [[ "$target" == "$FIXTURE_ID" ]] || exit 99
                        case "$SCENARIO" in
                          created|stop-failed) echo 'created 0001-01-01T00:00:00Z' ;;
                          previously-started) echo 'created 2026-01-01T00:00:00Z' ;;
                          exited-busy) echo 'exited 2026-01-01T00:00:00Z' ;;
                          unknown) exit 1 ;;
                        esac
                        ;;
                      *NetworkSettings*)
                        if [[ "$SCENARIO" == exited-busy ]]; then echo exited; else echo created; fi
                        ;;
                      *) exit 99 ;;
                    esac
                    ;;
                  exec)
                    case "$6" in
                      INFO) printf 'run_id:0123456789abcdef0123456789abcdef01234567\r\n' ;;
                      EVAL_RO) echo busy ;;
                      *) exit 99 ;;
                    esac
                    ;;
                  *) exit 99 ;;
                esac
            """).lstrip())
            fake.chmod(0o700)
            env = os.environ | {
                "PATH": f"{folder}:{os.environ['PATH']}", "TRACE": str(trace), "SCENARIO": scenario,
                "FIXTURE_ID": "a" * 64, "CACHE_IMAGE": "sha256:" + "b" * 64, "DRAIN_TIMEOUT_SECONDS": "0",
                "PREV_JAVA_ID": "previous-java", "PREV_WORKER_ID": "previous-worker",
                "HOST_DATA_PATH": str(folder), "REQUIRE_DASHBOARD_DB": "0",
                "RELEASE_GUARD": str(SCRIPT),
            }
            result = subprocess.run(["bash", "-ec", command], env=env, cwd=SCRIPT.parent.parent,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=10)
            return result, trace.read_text().splitlines() if trace.exists() else []

    def test_ambiguous_migration_cannot_start_either_worker(self):
        result, calls = self.run_startup("uncertain")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["create candidate"], result.stdout)

    def test_successful_start_keeps_candidate(self):
        result, calls = self.run_startup("started")
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(calls, ["create candidate", "start candidate"], result.stdout)

    def test_create_failure_restores_old_images(self):
        result, calls = self.run_startup("missing")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["stop java", "restore old images"], result.stdout)

    def test_failed_start_of_proven_never_started_candidate_restores_old_images(self):
        result, calls = self.run_startup("created")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["create candidate", "start candidate", "stop java", "restore old images"], result.stdout)

    def test_failed_java_stop_prevents_restore(self):
        result, calls = self.run_startup("stop-failed")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, ["create candidate", "start candidate", "stop java"], result.stdout)

    def test_never_skips_queue_guard_when_candidate_may_have_run(self):
        for scenario in ("previously-started", "exited-busy", "unknown"):
            with self.subTest(scenario=scenario):
                result, calls = self.run_startup(scenario)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(calls, ["create candidate", "start candidate"], result.stdout)
                self.assertIn("candidate worker is not proven idle", result.stdout)


class StatsSnapshotTests(unittest.TestCase):
    def test_stats_snapshot_distinguishes_missing_stream_from_redis_failure(self):
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        start = workflow.index("            stats_snapshot() {")
        end = workflow.index("            stats_snapshot before-deploy", start)
        snapshot = textwrap.dedent(workflow[start:end])
        for scenario, expected, unexpected in (
            ("success", "fixture-group", "WARN:"),
            ("missing", "Stats stream not created yet", "WARN:"),
            ("auth", "WARN: Redis stats snapshot unavailable", "fixture-sensitive-detail"),
        ):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as work:
                folder = Path(work)
                docker = folder / "docker"
                docker.write_text(textwrap.dedent(r"""
                    #!/usr/bin/env bash
                    set -eu
                    if [[ "$*" == "exec telegram-export-java-bot printenv STATS_STREAM_KEY" ]]; then
                      echo 'stats:fixture'
                      exit 0
                    fi
                    [[ "$1 $2 $3 $4 $6 $7" == 'exec telegram-export-redis sh -c sh stats:fixture' ]]
                    [[ "$5" == *'REDISCLI_AUTH='*'/run/secrets/REDIS_PASSWORD'* ]]
                    [[ "$5" == *'redis-cli -e XINFO GROUPS "$1"'* ]]
                    case "$SCENARIO" in
                      success) echo fixture-group ;;
                      missing) echo 'ERR no such key'; exit 1 ;;
                      auth) echo 'NOAUTH fixture-sensitive-detail' >&2; exit 1 ;;
                    esac
                """).lstrip())
                docker.chmod(0o700)
                result = subprocess.run(
                    ["bash", "-euc", snapshot + "\nstats_snapshot before-deploy\n"],
                    env=os.environ | {
                        "PATH": f"{folder}:{os.environ['PATH']}",
                        "HOST_DATA_PATH": work,
                        "SCENARIO": scenario,
                    },
                    capture_output=True, text=True, timeout=5,
                )
                output = result.stdout + result.stderr
                self.assertEqual(result.returncode, 0, output)
                self.assertIn(expected, output)
                self.assertNotIn(unexpected, output)


@unittest.skipUnless(shutil.which("redis-server") and shutil.which("redis-cli"),
                     "requires Redis 7 binaries on PATH")
class RedisFenceIntegrationTest(unittest.TestCase):
    def redis_guard_env(self, folder, socket):
        fake = folder / "docker"
        fake.write_text(textwrap.dedent(r"""
            #!/usr/bin/env bash
            case "$1" in
              ps) printf '%s\n' 'telegram-export-java-bot old-java' \
                      "telegram-export-worker ${CACHE_RECOVERY_WORKER:-old-worker}" 'telegram-export-redis old-redis' ;;
              inspect)
                case "$3:$4" in
                  '{{.State.Status}}:old-worker') echo running ;;
                  '{{.State.Status}}:'*) echo created ;;
                  '{{.State.Status}} {{.State.StartedAt}}:'*) echo 'created 0001-01-01T00:00:00Z' ;;
                  *NetworkSettings*:old-worker) echo 'shared-net|172.24.0.5|' ;;
                  *NetworkSettings*:old-redis) echo 'shared-net|172.24.0.2|' ;;
                  *) exit 99 ;;
                esac
                ;;
              exec) shift 6; exec redis-cli -e --raw -s "$TEST_REDIS_SOCKET" "$@" ;;
              stop) echo "$*" >> "$TEST_LOG" ;;
              *) exit 99 ;;
            esac
        """).lstrip())
        fake.chmod(0o755)
        return os.environ | {
            "PATH": f"{folder}:{os.environ['PATH']}",
            "DRAIN_TIMEOUT_SECONDS": "0",
            "TEST_REDIS_SOCKET": str(socket),
            "TEST_LOG": str(folder / "calls"),
        }

    def check_recovery_queue(self, command, env):
        def guard(recover):
            result = subprocess.run([str(SCRIPT)], text=True, capture_output=True, timeout=5,
                                    env=env | {"CACHE_RECOVERY_WORKER": "c" * 64 if recover else ""})
            return result.returncode == 0

        payload = '{"task_id":"waiting","user_id":42}'
        command("RPUSH", "telegram_export", payload)
        for key in ["job_json:waiting", "job_queue:waiting", "active_export:42"]:
            command("SET", key, "waiting", "EX", "3600")
        self.assertFalse(guard(False))
        self.assertTrue(guard(True))
        self.assertEqual(command("LINDEX", "telegram_export", "0"), payload)
        command("RPUSH", "telegram_export_processing", payload)
        self.assertFalse(guard(True))
        command("DEL", "telegram_export_processing", "telegram_export", "job_json:waiting",
                "job_queue:waiting", "active_export:42")

    def check_ttl(self, command, env):
        def ttl():
            return int(subprocess.check_output([str(SCRIPT), "--cache-ttl"], env=env, text=True))

        self.assertEqual(ttl(), 3600)
        command("RPUSH", "telegram_export", '{"task_id":"check","user_id":42}')
        self.assertEqual(ttl(), 0)
        for key in ["job_json:check", "job_queue:check", "active_export:42"]:
            command("SET", key, "check", "EX", "600")
        command("EXPIRE", "job_queue:check", "90")
        self.assertTrue(80 < ttl() <= 90)
        self.assertEqual(command("LLEN", "telegram_export"), "1")
        command("DEL", "telegram_export", "job_queue:check", "job_json:check", "active_export:42")

    def test_legacy_review_markers_are_ignored_but_live_sending_still_blocks(self):
        # A reviewed payload from the previous worker may still have the
        # staging markers that the old recovery path forgot to clear. It is
        # safe to account for those markers only when metadata points to the
        # exact payload in the matching review list. A live sending claim must
        # continue to block even when the payload is under review.
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            socket = folder / "redis.sock"
            config = folder / "redis.conf"
            config.write_text(f'port 0\nunixsocket {socket}\nsave ""\n'
                              'appendonly no\n')
            cli = [shutil.which("redis-cli"), "-e", "--raw", "-s", str(socket)]
            server = subprocess.Popen([shutil.which("redis-server"), str(config)],
                                      stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                      text=True)
            children = [server]
            self.addCleanup(self.stop_children, children)
            self.wait_until(lambda: socket.exists() or server.poll() is not None)
            if server.poll() is not None:
                self.fail(server.communicate()[0])

            def command(*args):
                return subprocess.check_output(cli + list(args), text=True, timeout=3).strip()

            self.assertEqual(command("PING"), "PONG")
            # Run the production recovery Lua against this isolated Redis
            # without importing worker dependencies (this ops harness also runs
            # in deploy CI, which installs only Redis binaries). An ambiguous,
            # potentially delivered payload must move to review with its
            # original metadata retained, while stale blocking markers clear.
            import ast
            import json

            worker_source = SCRIPT.parent.parent / "export-worker/queue_consumer.py"
            tree = ast.parse(worker_source.read_text())
            recovery = next(node for node in ast.walk(tree)
                            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))
                            and node.name == "recover_staging_jobs")
            recovery_lua = next(node.args[0].value for node in ast.walk(recovery)
                                if isinstance(node, ast.Call)
                                and isinstance(node.func, ast.Attribute)
                                and node.func.attr == "eval"
                                and node.args
                                and isinstance(node.args[0], ast.Constant)
                                and isinstance(node.args[0].value, str))
            payload_json = '{"task_id":"recovered-ambiguous"}'
            old_meta = json.dumps({"queue": "telegram_export_processing",
                                   "payload": payload_json})
            command("RPUSH", "telegram_export_processing", payload_json)
            command("SADD", "staging:jobs", "recovered-ambiguous")
            command("SET", "staging:meta:recovered-ambiguous", old_meta)
            command("SET", "job:processing:recovered-ambiguous", "stale")
            command("SET", "job:delivery-started:recovered-ambiguous",
                    "recovered-ambiguous")
            command("SET", "staging:recovery-attempts:recovered-ambiguous", "2")
            self.assertEqual(command("EVAL", recovery_lua, "3",
                                     "telegram_export_processing", "telegram_export",
                                     "telegram_export_recovery_review", "3", "1000", "2592000"), "3")
            self.assertEqual(command("LRANGE", "telegram_export_recovery_review",
                                     "0", "-1"), payload_json)
            review_records = command("LRANGE",
                                     "recovery:review:meta:telegram_export_recovery_review",
                                     "0", "-1").splitlines()
            self.assertEqual(len(review_records), 1)
            review_meta = json.loads(review_records[0])
            self.assertEqual(review_meta["payload"], payload_json)
            self.assertEqual(review_meta["staging_meta"], old_meta)
            self.assertEqual(command("EXISTS", "staging:meta:recovered-ambiguous",
                                     "job:processing:recovered-ambiguous",
                                     "job:delivery-started:recovered-ambiguous",
                                     "staging:recovery-attempts:recovered-ambiguous"), "0")

            # Evict the first review record. Its evidence markers must remain
            # gone, not leak when the bounded review list drops the record.
            second = '{"task_id":"recovered-unmatched"}'
            command("RPUSH", "telegram_export_processing", second)
            self.assertEqual(command("EVAL", recovery_lua, "3",
                                     "telegram_export_processing", "telegram_export",
                                     "telegram_export_recovery_review", "3", "1", "2592000"), "3")
            self.assertEqual(command("LRANGE", "telegram_export_recovery_review", "0", "-1"), second)
            self.assertEqual(command("EXISTS", "job:delivery-started:recovered-ambiguous",
                                     "staging:recovery-attempts:recovered-ambiguous"), "0")

            # Simulate the former recovery's on-disk state to prove the guard
            # can distinguish it safely from unrelated or active work.
            for task_id, staging in [
                ("reviewed-legacy", "telegram_export_processing"),
                ("reviewed-express", "telegram_export_express_processing"),
                ("reviewed-subscription", "telegram_export_subscription_processing"),
            ]:
                payload = json.dumps({"task_id": task_id}, separators=(",", ":"))
                command("RPUSH", "telegram_export_recovery_review", payload)
                command("SET", f"staging:meta:{task_id}",
                        json.dumps({"queue": staging, "payload": payload}, separators=(",", ":")))
                command("SET", f"job:processing:{task_id}", "stale")
                command("SET", f"job:delivery-started:{task_id}", task_id)

            guard_env = self.redis_guard_env(folder, socket)
            self.check_recovery_queue(command, guard_env)
            result = subprocess.run([str(SCRIPT)], env=guard_env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=5)
            self.assertEqual(result.returncode, 0, result.stdout)
            self.check_ttl(command, guard_env)
            # The same legacy markers still block when the review payload does
            # not match, so unrelated work cannot be hidden behind a review.
            command("SET", "staging:meta:unrelated",
                    '{"queue":"telegram_export_processing","payload":"{\\"task_id\\":\\"unrelated\\"}"}')
            result = subprocess.run([str(SCRIPT)], env=guard_env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=5)
            self.assertNotEqual(result.returncode, 0, result.stdout)

            command("DEL", "staging:meta:unrelated")
            active_payload = '{"task_id":"active-send"}'
            command("RPUSH", "telegram_export_processing", active_payload)
            command("SADD", "staging:jobs", "active-send")
            active_meta = json.dumps({"queue": "telegram_export_processing",
                                      "payload": active_payload})
            command("SET", "staging:meta:active-send", active_meta)
            command("SET", "job:processing:active-send", "active")
            command("SET", "job:delivery-started:active-send", "active-send")
            command("SET", "job:sending:active-send", "active-send")
            self.assertEqual(command("EVAL", recovery_lua, "3",
                                     "telegram_export_processing", "telegram_export",
                                     "telegram_export_recovery_review", "3", "1000", "2592000"), "3")
            self.assertEqual(command("EXISTS", "job:sending:active-send"), "1")
            self.assertEqual(command("EXISTS", "job:delivery-started:active-send"), "0")
            result = subprocess.run([str(SCRIPT)], env=guard_env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=5)
            self.assertNotEqual(result.returncode, 0, result.stdout)

    def test_fence_holds_enqueue_until_old_blocking_claim_is_disconnected(self):
        # Private Unix socket, database and synthetic credentials; no container,
        # network endpoint, or existing Redis instance is used.
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            socket = folder / "redis.sock"
            config = folder / "redis.conf"
            config.write_text(f'port 0\nunixsocket {socket}\nsave ""\n'
                              'appendonly no\nrequirepass synthetic-guard-test-only\n')
            redis_env = os.environ | {"REDISCLI_AUTH": "synthetic-guard-test-only"}
            cli = [shutil.which("redis-cli"), "-e", "--raw", "-s", str(socket)]
            server = subprocess.Popen([shutil.which("redis-server"), str(config)],
                                      stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                      text=True)
            children = [server]
            self.addCleanup(self.stop_children, children)
            self.wait_until(lambda: socket.exists() or server.poll() is not None)
            if server.poll() is not None:
                self.fail(server.communicate()[0])

            def command(*args):
                return subprocess.check_output(cli + list(args), env=redis_env, text=True,
                                               timeout=3).strip()

            self.assertEqual(command("PING"), "PONG")
            claim = subprocess.Popen(cli + ["BLMOVE", "telegram_export",
                                            "telegram_export_processing", "LEFT", "RIGHT", "12"],
                                     env=redis_env, stdout=subprocess.PIPE,
                                     stderr=subprocess.PIPE, text=True)
            children.insert(0, claim)
            self.wait_until(lambda: "cmd=blmove" in command("CLIENT", "LIST"))
            fake = folder / "docker"
            fake.write_text(textwrap.dedent(r"""
                #!/usr/bin/env bash
                case "$1" in
                  ps) printf '%s\n' 'telegram-export-java-bot old-java' \
                          'telegram-export-worker old-worker' 'telegram-export-redis old-redis' ;;
                  inspect)
                    case "$3:$4" in
                      '{{.State.Status}}:old-worker') echo running ;;
                      *NetworkSettings*:old-worker) echo 'shared-net|172.24.0.5|' ;;
                      *NetworkSettings*:old-redis) echo 'shared-net|172.24.0.2|' ;;
                      *) exit 99 ;;
                    esac
                    ;;
                  exec) shift 6; exec redis-cli -e --raw -s "$TEST_REDIS_SOCKET" "$@" ;;
                  stop)
                    touch "$TEST_STOP_STARTED"
                    for _ in {1..100}; do
                      if [[ -f "$TEST_ALLOW_STOP" ]]; then kill "$TEST_CLAIM_PID"; exit $?; fi
                      sleep .02
                    done
                    exit 1 ;;
                  *) exit 99 ;;
                esac
            """).lstrip())
            fake.chmod(0o755)
            stop_started = folder / "stop-started"
            allow_stop = folder / "allow-stop"
            guard_env = redis_env | {
                "PATH": f"{work}:{os.environ['PATH']}",
                "DRAIN_TIMEOUT_SECONDS": "0",
                "TEST_REDIS_SOCKET": str(socket),
                "TEST_STOP_STARTED": str(stop_started),
                "TEST_ALLOW_STOP": str(allow_stop),
                "TEST_CLAIM_PID": str(claim.pid),
            }
            guard = subprocess.Popen([str(SCRIPT)], env=guard_env, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True)
            children.insert(0, guard)
            self.wait_until(lambda: stop_started.exists() or guard.poll() is not None)
            if guard.poll() is not None:
                self.fail(guard.communicate()[0])
            writer = subprocess.Popen(cli + ["RPUSH", "telegram_export", "synthetic-payload"],
                                      env=redis_env, stdout=subprocess.PIPE,
                                      stderr=subprocess.PIPE, text=True)
            children.insert(0, writer)
            with self.assertRaises(subprocess.TimeoutExpired):
                writer.wait(timeout=0.15)
            self.assertEqual(command("LLEN", "telegram_export"), "0")
            self.assertEqual(command("LLEN", "telegram_export_processing"), "0")
            allow_stop.touch()
            output, _ = guard.communicate(timeout=5)
            self.assertEqual(guard.returncode, 0, output)
            self.assertEqual(writer.communicate(timeout=3)[0].strip(), "1")
            self.assertEqual(command("LRANGE", "telegram_export", "0", "-1"), "synthetic-payload")
            self.assertEqual(command("LLEN", "telegram_export_processing"), "0")

    @staticmethod
    def wait_until(condition):
        deadline = time.monotonic() + 3
        while not condition():
            if time.monotonic() >= deadline:
                raise TimeoutError("synthetic event did not arrive")
            time.sleep(0.01)

    @staticmethod
    def stop_children(children):
        for process in children:
            if process.poll() is None:
                process.kill()
            process.communicate(timeout=3)


class DockerGuardIntegrationTest(unittest.TestCase):
    def test_busy_queue_refuses_then_idle_queue_stops_only_worker(self):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock",
                            "DRAIN_TIMEOUT_SECONDS": "0"}
        env.pop("DOCKER_CONTEXT", None)

        def docker(*args):
            return subprocess.check_output(["docker", *args], env=env, text=True,
                                           stderr=subprocess.STDOUT, timeout=120).strip()

        def cleanup(*args):
            subprocess.run(["docker", *args], env=env, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=30, check=False)

        names = ("telegram-export-java-bot", "telegram-export-worker", "telegram-export-redis")
        existing = docker("ps", "-a", "--format", "{{.Names}}").splitlines()
        self.assertFalse(set(names) & set(existing), "production container names already exist")
        docker("pull", "redis:7-alpine")
        network = docker("network", "create", "queue-guard-test-" + uuid.uuid4().hex)
        self.addCleanup(cleanup, "network", "rm", network)
        containers = []
        for name in names:
            command = ("redis-server", "--save", "", "--appendonly", "no") if name == names[2] else ("sleep", "300")
            container = docker("create", "--network", network, "--name", name,
                               "redis:7-alpine", *command)
            self.addCleanup(cleanup, "rm", "-f", container)
            docker("start", container)
            containers.append(container)
        redis = containers[2]
        deadline = time.monotonic() + 15
        while subprocess.run(["docker", "exec", redis, "redis-cli", "ping"], env=env,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            if time.monotonic() >= deadline:
                self.fail("Redis did not become ready")
            time.sleep(0.1)
        self.assertEqual(docker("exec", redis, "redis-cli", "LPUSH", "telegram_export", "fixture"), "1")
        busy = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertEqual(busy.returncode, 1, busy.stdout + busy.stderr)
        self.assertIn("queue is busy", busy.stderr)
        self.assertEqual(docker("exec", redis, "redis-cli", "LRANGE", "telegram_export", "0", "-1"), "fixture")
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", containers[1]), "running")
        docker("exec", redis, "redis-cli", "DEL", "telegram_export")
        idle = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertEqual(idle.returncode, 0, idle.stdout + idle.stderr)
        self.assertEqual(idle.stdout.strip(), containers[1])
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", containers[1]), "exited")
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", containers[0]), "running")
        self.assertEqual(docker("inspect", "--format", "{{.State.Status}}", redis), "running")


if __name__ == "__main__":
    unittest.main()
