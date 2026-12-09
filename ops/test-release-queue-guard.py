#!/usr/bin/env python3
"""Exercise the release guard with synthetic Docker and Redis replies."""
import os
import shutil
import subprocess
import tempfile
import textwrap
import time
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("release-queue-guard.sh")


class ReleaseQueueGuardTests(unittest.TestCase):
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
                    echo "telegram-export-worker old-worker"
                    echo "telegram-export-redis old-redis"
                    ;;
                  inspect)
                    echo "running 172.24.0.5"
                    ;;
                  exec)
                    [[ "$2 $3 $4 $5" == 'telegram-export-redis redis-cli -e --raw' ]] || exit 99
                    shift 5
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
                            if [[ "${FAKE_OLD_CLIENT:-}" == true ]]; then
                              echo 'id=123 addr=172.24.0.5:45361 cmd=blmove'
                            fi ;;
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
            env = os.environ | {
                "PATH": f"{tmp}:{os.environ['PATH']}",
                "FAKE_LOG": str(log),
                "FAKE_STACK": stack,
                "FAKE_SNAPSHOTS": snapshots,
                "DRAIN_TIMEOUT_SECONDS": "0",
            } | overrides
            result = subprocess.run([str(SCRIPT)], env=env, text=True,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    timeout=5)
            return result, log.read_text().splitlines() if log.exists() else []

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

    def test_refuses_unbounded_wait(self):
        result, calls = self.run_guard("", DRAIN_TIMEOUT_SECONDS="1800")
        self.assertEqual(result.returncode, 2)
        self.assertFalse(calls)


@unittest.skipUnless(shutil.which("redis-server") and shutil.which("redis-cli"),
                     "requires Redis 7 binaries on PATH")
class RedisFenceIntegrationTest(unittest.TestCase):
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
                  inspect) echo 'running 172.24.0.5' ;;
                  exec) shift 3; exec redis-cli -s "$TEST_REDIS_SOCKET" "$@" ;;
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


if __name__ == "__main__":
    unittest.main()
