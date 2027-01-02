#!/usr/bin/env python3
"""Exercise release guard failures and the live Docker/Redis stop sequence."""
import json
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
ADDRESS_CHECK = Path(__file__).with_name("release-queue-addresses.py")


class DockerStack:
    def redis_guard_env(self, worker_args=None):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock", "DRAIN_TIMEOUT_SECONDS": "0"}
        env.pop("DOCKER_CONTEXT", None)
        env.pop("CACHE_RECOVERY_WORKER", None)
        self.docker_env = env
        names = ("telegram-export-java-bot", "telegram-export-worker", "telegram-export-redis")
        self.assertFalse(set(names) & set(self.docker("ps", "-a", "--format", "{{.Names}}").splitlines()))
        self.docker("image", "inspect", "redis:7-alpine")
        network = self.docker("network", "create", "--internal", "queue-guard-test-" + uuid.uuid4().hex)
        self.addCleanup(self.docker_cleanup, "network", "rm", network)
        self.network = network
        for name, args in ((names[0], ("redis:7-alpine", "sleep", "300")),
                           (names[1], worker_args or ("redis:7-alpine", "sleep", "300")),
                           (names[2], ("-e", "REDISCLI_AUTH=synthetic-guard-test-only", "redis:7-alpine",
                                       "redis-server", "--save", "", "--appendonly", "no",
                                       "--requirepass", "synthetic-guard-test-only"))):
            container = self.docker("create", "--network", network, "--name", name, *args)
            self.addCleanup(self.docker_cleanup, "rm", "-f", container)
            self.docker("start", container)
            if name == names[1]:
                self.worker = container
            if name == names[2]:
                self.redis = container
        self.wait_until(lambda: subprocess.run(
            ["docker", "exec", self.redis, "redis-cli", "ping"], env=env,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0)
        return env

    def docker(self, *args):
        return subprocess.check_output(["docker", *args], env=self.docker_env, text=True, timeout=30).strip()

    def docker_cleanup(self, *args):
        subprocess.run(["docker", *args], env=self.docker_env, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=30, check=False)

    @staticmethod
    def wait_until(condition):
        deadline = time.monotonic() + 15
        while not condition():
            if time.monotonic() >= deadline:
                raise TimeoutError("synthetic event did not arrive")
            time.sleep(0.01)


class ReleaseQueueGuardTests(DockerStack, unittest.TestCase):
    def test_unstarted_status_requires_the_docker_zero_timestamp(self):
        env = self.redis_guard_env()
        self.docker("rm", "-f", self.worker)
        self.worker = self.docker("create", "--network", self.network, "--name", "telegram-export-worker",
                                  "redis:7-alpine", "sleep", "300")
        self.addCleanup(self.docker_cleanup, "rm", "-f", self.worker)
        actual = self.docker("inspect", "--format", "{{.State.Status}} {{.State.StartedAt}}", self.worker)
        source = SCRIPT.read_text()
        start = "queue_guard_is_never_started() {"
        function = start + source.split(start, 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        for status, accepted in ((actual, True), ("created 2026-01-01T00:00:00Z", False),
                                 ("exited 0001-01-01T00:00:00Z", False)):
            with self.subTest(status=status):
                result = subprocess.run(["bash", "-c", function + 'queue_guard_is_never_started "$1"',
                                         "bash", status], env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode == 0, accepted, result.stderr)

    def test_recovery_requires_the_exact_real_never_started_container(self):
        env = self.redis_guard_env()
        self.docker("rm", "-f", self.worker)
        self.worker = self.docker("create", "--network", self.network, "--name", "telegram-export-worker",
                                  "redis:7-alpine", "sleep", "300")
        self.addCleanup(self.docker_cleanup, "rm", "-f", self.worker)
        for recovery in ("", "d" * 64, self.worker):
            with self.subTest(recovery=recovery):
                result = subprocess.run([str(SCRIPT)], env=env | {"CACHE_RECOVERY_WORKER": recovery},
                                        text=True, capture_output=True, timeout=30)
                self.assertEqual(result.returncode == 0, recovery == self.worker, result.stderr)
                self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "created")
                self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                             "telegram-export-java-bot"), "running")
        self.docker("start", self.worker)
        result = subprocess.run([str(SCRIPT)], env=env | {"CACHE_RECOVERY_WORKER": self.worker},
                                text=True, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")

    def test_idle_only_stops_worker_inside_write_fence(self):
        env = self.redis_guard_env()
        self.docker("exec", self.redis, "redis-cli", "CONFIG", "SET", "slowlog-log-slower-than", "0")
        self.docker("exec", self.redis, "redis-cli", "SLOWLOG", "RESET")
        result = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        entries = json.loads(self.docker("exec", self.redis, "redis-cli", "--json", "SLOWLOG", "GET", "100"))
        commands = [tuple(str(arg).upper() for arg in entry[3][:2]) for entry in reversed(entries)]
        observed = [command[0] if command[0] != "CLIENT" else " ".join(command)
                    for command in commands if command[0] in {"INFO", "EVAL_RO", "CLIENT"}]
        self.assertEqual(observed, ["INFO", "INFO", "EVAL_RO", "CLIENT PAUSE", "INFO", "EVAL_RO",
                                    "CLIENT LIST", "INFO", "EVAL_RO", "CLIENT UNPAUSE"])
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "exited")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")

    def test_ordinary_legacy_inflight_drains_while_java_remains_alive(self):
        env = self.redis_guard_env() | {"DRAIN_TIMEOUT_SECONDS": "30"}
        self.docker("exec", self.redis, "redis-cli", "CONFIG", "SET", "slowlog-log-slower-than", "0")
        self.docker("exec", self.redis, "redis-cli", "SLOWLOG", "RESET")
        self.docker("exec", self.redis, "redis-cli", "RPUSH", "telegram_export_processing", "inflight")
        process = subprocess.Popen([str(SCRIPT)], env=env, text=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        try:
            self.wait_until(lambda: "EVAL_RO" in self.docker(
                "exec", self.redis, "redis-cli", "SLOWLOG", "GET", "100"))
            self.assertIsNone(process.poll())
            self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
            self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                         "telegram-export-java-bot"), "running")
            self.docker("exec", self.redis, "redis-cli", "DEL", "telegram_export_processing")
            output, _ = process.communicate(timeout=35)
            self.assertEqual(process.returncode, 0, output)
            self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "exited")
            self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                         "telegram-export-java-bot"), "running")
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate()

    def test_ambiguous_or_potentially_sent_at_deadline_leaves_services_untouched(self):
        env = self.redis_guard_env()
        self.docker("exec", self.redis, "redis-cli", "RPUSH", "telegram_export_processing",
                    '{"task_id":"possibly-sent"}')
        result = subprocess.run([str(SCRIPT)], env=env, text=True,
                                capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "LLEN",
                                     "telegram_export_processing"), "1")

    def test_raced_task_aborts_without_stopping_either_service(self):
        env = self.redis_guard_env()
        source = SCRIPT.read_text()
        log_function = source.split("\nlog() {", 1)[1].split("\n", 1)[0]
        redis_function = "redis() {" + source.split("redis() {", 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        snapshot_function = "snapshot() {" + source.split("snapshot() {", 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        fence_function = "queue_guard_acquire_fence() {" + source.split(
            "queue_guard_acquire_fence() {", 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        command = f"""
            set -euo pipefail
            log() {{{log_function}
            {redis_function}
            {snapshot_function}
            {fence_function}
            redis_id=$(redis INFO server | sed -n 's/^run_id:\\([0-9a-f]*\\)\\r\\{{0,1\\}}$/\\1/p')
            worker_state=running
            [[ $(snapshot) == idle ]]
            redis RPUSH telegram_export_processing raced >/dev/null
            fence=0
            if queue_guard_acquire_fence; then exit 1; fi
            [[ $fence == 1 ]]
            [[ $(redis CLIENT UNPAUSE) == OK ]]
        """
        result = subprocess.run(["bash", "-c", command], env=env, text=True,
                                capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("work appeared before the release fence", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "LLEN",
                                     "telegram_export_processing"), "1")

    def test_post_stop_uncertainty_never_restarts_legacy_consumer(self):
        env = self.redis_guard_env(("-e", "REDISCLI_AUTH=synthetic-guard-test-only", "redis:7-alpine",
                                    "sh", "-c", "until redis-cli -h telegram-export-redis ping; do sleep .1; done; "
                                    "exec redis-cli -h telegram-export-redis BLMOVE telegram_export "
                                    "telegram_export_processing LEFT RIGHT 0"))
        self.wait_until(lambda: "cmd=blmove" in self.docker("exec", self.redis, "redis-cli", "CLIENT", "LIST"))
        address = self.docker("inspect", "--format",
                              "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", self.worker)
        self.assertTrue(address)
        source = SCRIPT.read_text()
        log_function = source.split("\nlog() {", 1)[1].split("\n", 1)[0]
        functions = []
        for name in ("redis", "queue_guard_verify_worker_disconnected"):
            start = f"{name}() {{"
            functions.append(start + source.split(start, 1)[1].split("\n}\n", 1)[0] + "\n}\n")
        command = f"""
            set -euo pipefail
            log() {{{log_function}
            {''.join(functions)}
            worker_addresses=$ADDRESS
            queue_guard_verify_worker_disconnected "$CHECK"
        """
        result = subprocess.run(["bash", "-c", command],
                                env=env | {"ADDRESS": address, "CHECK": str(ADDRESS_CHECK)},
                                text=True, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertIn("a previous worker connection is still present", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")

    def test_work_detected_after_stop_never_restarts_the_worker(self):
        env = self.redis_guard_env()
        source = SCRIPT.read_text()
        log_function = source.split("\nlog() {", 1)[1].split("\n", 1)[0]
        functions = []
        for name in ("redis", "snapshot", "queue_guard_acquire_fence", "queue_guard_verify_post_stop"):
            start = f"{name}() {{"
            functions.append(start + source.split(start, 1)[1].split("\n}\n", 1)[0] + "\n}\n")
        command = f"""
            set -euo pipefail
            log() {{{log_function}
            {''.join(functions)}
            redis_id=$(redis INFO server | sed -n 's/^run_id:\\([0-9a-f]*\\)\\r\\{{0,1\\}}$/\\1/p')
            worker_state=running
            fence=0
            safe_to_restart=0
            [[ $(snapshot) == idle ]]
            queue_guard_acquire_fence
            docker stop --time 6 "$WORKER" >/dev/null
            [[ $(redis CLIENT UNPAUSE) == OK ]]
            redis RPUSH telegram_export_processing raced >/dev/null
            if queue_guard_verify_post_stop; then exit 1; fi
            [[ $safe_to_restart == 0 ]]
        """
        result = subprocess.run(["bash", "-c", command], env=env | {"WORKER": self.worker},
                                text=True, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("could not verify queue ownership after worker stop", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "exited")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "LLEN",
                                     "telegram_export_processing"), "1")

    def test_unverifiable_connections_after_stop_never_restart_worker(self):
        env = self.redis_guard_env()
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "ACL", "SETUSER",
                                     "default", "-client|list"), "OK")
        result = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertIn("could not verify that the previous worker disconnected", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "exited")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")

    def test_real_stop_failure_does_not_restart_worker(self):
        env = self.redis_guard_env()
        started = self.docker("inspect", "--format", "{{.State.StartedAt}}", self.worker)
        source = SCRIPT.read_text()
        log_function = source.split("\nlog() {", 1)[1].split("\n", 1)[0]
        start = "queue_guard_stop_worker() {"
        function = start + source.split(start, 1)[1].split("\n}\n", 1)[0] + "\n}\n"
        command = f"""
            set -euo pipefail
            log() {{{log_function}
            {function}
            worker=$WORKER
            worker_state=running
            stop_attempted=0
            safe_to_restart=0
            if queue_guard_stop_worker; then exit 1; fi
            [[ $stop_attempted == 1 && $safe_to_restart == 0 ]]
        """
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run(["bash", "-c", command], env=env | {"WORKER": self.worker,
                                    "DOCKER_HOST": "unix://" + tmp + "/absent.sock"},
                                    text=True, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("could not confirm worker stopped", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.StartedAt}}", self.worker), started)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")

    def test_known_idle_abort_resumes_exact_previous_worker(self):
        env = self.redis_guard_env()
        started = self.docker("inspect", "--format", "{{.State.StartedAt}}", self.worker)
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "ACL", "SETUSER",
                                     "default", "-client|unpause"), "OK")
        result = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertIn("could not release the Redis write fence", result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertNotEqual(self.docker("inspect", "--format", "{{.State.StartedAt}}", self.worker), started)
        self.assertEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-worker"), self.worker)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                     "telegram-export-java-bot"), "running")

    def test_acl_errors_and_uncertain_snapshot_fail_closed(self):
        env = self.redis_guard_env()

        def command(*args):
            return self.docker("exec", self.redis, "redis-cli", *args)

        cases = (
            ("snapshot ACL", ("ACL", "SETUSER", "default", "-eval_ro"),
             ("ACL", "SETUSER", "default", "+eval_ro")),
            ("pause ACL", ("ACL", "SETUSER", "default", "-client|pause"),
             ("ACL", "SETUSER", "default", "+client|pause")),
            ("snapshot limit", ("EVAL", "for i=1,8193 do redis.call('SET', 'limit:'..i, '1') end return 'OK'", "0"),
             ("FLUSHDB",)),
        )
        for name, setup, reset in cases:
            with self.subTest(case=name):
                self.assertEqual(command(*setup), "OK")
                try:
                    result = subprocess.run([str(SCRIPT)], env=env, text=True,
                                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                            timeout=30)
                    self.assertNotEqual(result.returncode, 0, result.stdout)
                    self.assertNotIn("NOPERM", result.stdout)
                    self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
                    self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}",
                                                 "telegram-export-java-bot"), "running")
                finally:
                    self.assertEqual(command(*reset), "OK")

    def test_first_install_only_when_inventory_succeeded_and_all_absent(self):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock", "DRAIN_TIMEOUT_SECONDS": "0"}
        env.pop("DOCKER_CONTEXT", None)
        existing = subprocess.check_output(["docker", "ps", "-a", "--format", "{{.Names}}"],
                                           env=env, text=True, timeout=10).splitlines()
        names = {"telegram-export-java-bot", "telegram-export-worker", "telegram-export-redis"}
        self.assertFalse(names & set(existing))
        absent = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=10)
        self.assertEqual(absent.returncode, 0, absent.stderr)
        self.assertEqual(absent.stdout, "")
        container = subprocess.check_output(["docker", "create", "--name", "telegram-export-java-bot",
                                             "redis:7-alpine", "sleep", "300"], env=env,
                                            text=True, timeout=30).strip()
        self.addCleanup(subprocess.run, ["docker", "rm", "--force", container], env=env,
                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30, check=False)
        partial = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=10)
        self.assertEqual(partial.returncode, 1, partial.stderr)
        self.assertIn("incomplete prior stack", partial.stderr)
        self.assertEqual(subprocess.check_output(["docker", "inspect", "--format", "{{.State.Status}}", container],
                                                  env=env, text=True, timeout=10).strip(), "created")
        with tempfile.TemporaryDirectory() as work:
            failed = subprocess.run([str(SCRIPT)], env=env | {"DOCKER_HOST": f"unix://{work}/missing.sock"},
                                    text=True, capture_output=True, timeout=10)
        self.assertEqual(failed.returncode, 1, failed.stderr)
        self.assertIn("cannot inspect the current deployment", failed.stderr)

    def check_addresses(self, mode, *args, clients=""):
        return subprocess.run(["python3", str(ADDRESS_CHECK), mode, *args], input=clients,
                              text=True, capture_output=True, timeout=5)

    def test_legacy_network_name_and_ipv6_do_not_block_verified_rollout(self):
        for worker, redis in (("legacy|172.24.0.5|", "legacy|172.24.0.2|"),
                              ("shared|172.24.0.5|fd00::5", "shared|172.24.0.2|fd00::2")):
            with self.subTest(worker=worker):
                result = self.check_addresses("networks", worker, redis)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("172.24.0.5", result.stdout.split())
                if "fd00" in worker:
                    self.assertIn("fd00::5", result.stdout.split())

    def test_protects_old_worker_connections_even_when_redis_reformats_address(self):
        for address in ("[fd00:0:0:0:0:0:0:5]:45361", "[::ffff:172.24.0.5]:45361"):
            with self.subTest(address=address):
                result = self.check_addresses("clients", "172.24.0.5 fd00::5", clients=f"id=123 addr={address} cmd=blmove\n")
                self.assertEqual(result.returncode, 3)
        absent = self.check_addresses("clients", "172.24.0.5", clients=
                                     "id=123 addr=172.24.0.55:45361 cmd=blmove\n"
                                     "id=124 addr=/tmp/redis.sock:0 cmd=client|list\n")
        self.assertEqual(absent.returncode, 0)

    def test_docker_invalid_ip_placeholder_means_no_second_address(self):
        result = self.check_addresses("networks", "shared|172.24.0.5|invalid IP",
                                      "shared|172.24.0.2|invalid IP")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "172.24.0.5")

    def test_unrelated_or_malformed_network_leaves_previous_worker_running(self):
        for redis in ("other|172.25.0.2|", "shared|172.24.0.2|unparseable"):
            with self.subTest(redis=redis):
                result = self.check_addresses("networks", "shared|172.24.0.5|", redis)
                self.assertNotEqual(result.returncode, 0)
        env = self.redis_guard_env()
        self.docker("network", "disconnect", self.network, self.worker)
        result = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=30)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")

    def test_refuses_unbounded_wait(self):
        with tempfile.TemporaryDirectory() as work:
            env = os.environ | {"DRAIN_TIMEOUT_SECONDS": "1800", "DOCKER_HOST": f"unix://{work}/missing.sock"}
            env.pop("DOCKER_CONTEXT", None)
            result = subprocess.run([str(SCRIPT)], env=env, text=True, capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 2)
        self.assertIn("drain timeout must be 0..60 seconds", result.stderr)
        self.assertNotIn("cannot inspect the current deployment", result.stderr)


class WorkerStartupRollbackTests(DockerStack, unittest.TestCase):
    def test_real_rollback_preserves_running_stack_when_queue_is_busy(self):
        env = self.redis_guard_env()
        self.docker("exec", self.redis, "redis-cli", "RPUSH", "telegram_export_processing", "inflight")
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        body = workflow.split("            rollback() {\n", 1)[1].split("\n            }", 1)[0]
        command = "rollback() {\n" + textwrap.dedent(body) + "\n}\nrollback\n"
        result = subprocess.run(
            ["bash", "-euc", command], env=env | {
                "CACHE_START_BLOCKED": "0", "CANDIDATE_WORKER_MAY_HAVE_RUN": "1",
                "RELEASE_GUARD": str(SCRIPT),
            }, capture_output=True, text=True, timeout=30,
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("candidate worker is not proven idle", result.stdout + result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", self.worker), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", "telegram-export-java-bot"), "running")
        self.assertEqual(self.docker("exec", self.redis, "redis-cli", "LLEN", "telegram_export_processing"), "1")

    def prepare_startup(self, scenario):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        self.docker_env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock"}
        self.docker_env.pop("DOCKER_CONTEXT", None)
        names = {"telegram-export-java-bot", "telegram-export-worker", "telegram-export-redis",
                 "telegram-export-cache-migration"}
        self.assertFalse(names & set(self.docker("ps", "-a", "--format", "{{.Names}}").splitlines()))
        self.docker("image", "inspect", "python:3.11-slim")
        self.docker("image", "inspect", "redis:7-alpine")
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        image = "queue-guard-worker:" + uuid.uuid4().hex
        project = "queueguard" + uuid.uuid4().hex
        self.build_startup_image(root, image, project)
        self.addCleanup(self.docker_cleanup, "image", "rm", "-f", image)
        self.addCleanup(self.cleanup_project, project)
        self.docker_env["COMPOSE_PROJECT_NAME"] = project
        cache = root / "cache"
        cache.mkdir()
        self.addCleanup(self.restore_cache_owner, image, cache)
        self.initialize_cache(image, cache)
        candidate = root / "candidate"
        previous = root / "previous"
        candidate.mkdir()
        previous.mkdir()
        for directory in (candidate, previous):
            (directory / ".env").write_text('AI_MASTER_KEY=""\n')
        normal = self.compose_file(image, "sleep 300")
        (previous / "docker-compose.prod.yml").write_text(normal)
        worker_command = "/missing-queue-guard-command" if scenario in ("created", "stop-failed") else "sleep 300"
        missing = root / "does-not-exist"
        (candidate / "docker-compose.prod.yml").write_text(
            self.compose_file(image, worker_command, missing if scenario == "missing" else None))
        env = self.docker_env | {
            "HOST_DATA_PATH": str(root), "DEPLOY_ROOT": str(root),
            "DEPLOY_CANDIDATE": str(candidate), "DEPLOY_PREVIOUS": str(previous),
            "CACHE_VOLUME": str(cache), "CACHE_IMAGE": self.docker("image", "inspect", "--format", "{{.Id}}", image),
            "CACHE_SHA": "a" * 40, "CACHE_RESERVE": "512", "CACHE_MODE": "incremental",
            "CACHE_MIGRATION_SECONDS": "30", "CACHE_RESTORE_SECONDS": "60",
            "PREV_JAVA_ID": self.docker("image", "inspect", "--format", "{{.Id}}", "redis:7-alpine"),
            "PREV_WORKER_ID": self.docker("image", "inspect", "--format", "{{.Id}}", image),
            "REQUIRE_DASHBOARD_DB": "0", "RELEASE_GUARD": str(SCRIPT.resolve()),
            "CANDIDATE_WORKER_MAY_HAVE_RUN": "0", "DRAIN_TIMEOUT_SECONDS": "0",
        }
        compose = ["docker", "compose", "--project-directory", str(root), "-f",
                   str(candidate / "docker-compose.prod.yml"), "--env-file", str(candidate / ".env")]
        subprocess.run(compose + ["up", "-d", "--no-deps", "java-bot"], env=env, check=True,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=60)
        java = self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot")
        if scenario == "uncertain":
            self.docker("run", "--rm", "--network", "none", "--user", "0:0",
                        "--mount", f"type=bind,src={cache},dst=/data/cache",
                        image, "chmod", "000", "/data/cache/messages.db")
        return env, java

    def build_startup_image(self, root, image, project):
        build = root / "build"
        build.mkdir()
        for name in ("cache_migration.py", "cache_journal.py", "cache_snapshot.py",
                     "cache_schema.py", "message_cache.py"):
            shutil.copyfile(SCRIPT.parent.parent / "export-worker" / name, build / name)
        (build / "Dockerfile").write_text(
            "FROM python:3.11-slim\nWORKDIR /app\nCOPY . /app/\nLABEL fixture=" + project + "\n")
        subprocess.run(["docker", "build", "--network", "none", "-t", image, str(build)],
                       env=self.docker_env | {"DOCKER_BUILDKIT": "0"},
                       check=True, capture_output=True, text=True, timeout=180)
    def initialize_cache(self, image, cache):
        setup = (
            "import os, sqlite3; from cache_schema import CACHE_SCHEMA; "
            "os.chown('/data/cache',999,999); os.chmod('/data/cache',0o700); "
            "os.setgid(999); os.setuid(999); os.umask(0o077); "
            "db=sqlite3.connect('/data/cache/messages.db'); "
            "db.execute('PRAGMA page_size=8192'); db.execute('PRAGMA auto_vacuum=INCREMENTAL'); "
            "db.executescript(CACHE_SCHEMA); "
            "db.executemany('INSERT INTO cache_metadata(key,value) VALUES (?,?)',"
            "[('canonical_content_version','2'),('date_coverage_semantics_version','2'),"
            "('artifact_invalidation','1')]); "
            "db.execute(\"INSERT INTO messages(chat_id,topic_id,msg_id,msg_ts,data) VALUES (1,0,7,42,x'616263')\"); "
            "db.commit(); db.execute('PRAGMA wal_checkpoint(TRUNCATE)'); db.close()"
        )
        self.docker("run", "--rm", "--network", "none", "--user", "0:0",
                    "--mount", f"type=bind,src={cache},dst=/data/cache", image, "python", "-c", setup)

    @staticmethod
    def compose_file(image, command, missing=None):
        volume = ""
        if missing is not None:
            volume = ("    volumes:\n      - type: bind\n        source: " + str(missing) +
                      "\n        target: /missing\n        bind:\n          create_host_path: false\n")
        return ("services:\n  java-bot:\n    image: redis:7-alpine\n"
                "    container_name: telegram-export-java-bot\n    network_mode: none\n"
                "    command: [sleep, '300']\n  python-worker:\n    image: " + image +
                "\n    container_name: telegram-export-worker\n    network_mode: none\n"
                "    command: [" + ", ".join(repr(part) for part in command.split()) + "]\n" + volume)

    def cleanup_project(self, project):
        ids = self.docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + project).splitlines()
        if ids:
            self.docker_cleanup("rm", "-f", *ids)

    def restore_cache_owner(self, image, cache):
        self.docker_cleanup("run", "--rm", "--network", "none", "--user", "0:0",
                            "--mount", f"type=bind,src={cache},dst=/data/cache", image,
                            "sh", "-c", 'chmod -R u+rwX /data/cache && chown -R "$1:$2" /data/cache',
                            "sh", str(os.getuid()), str(os.getgid()))

    def startup_script(self, scenario):
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        rollback = workflow.split("            rollback() {\n", 1)[1].split("\n            }", 1)[0]
        launch = workflow.split('            echo "Запускаем python-worker..."\n', 1)[1]
        launch = launch.split('            WORKER_OK=""', 1)[0]
        fail_stop = 'export DOCKER_HOST="unix://$DEPLOY_ROOT/absent.sock"\n' if scenario == "stop-failed" else ""
        return (
            f"source {str((SCRIPT.parent / 'production-compose.sh').resolve())!r}\n"
            f"source {str((SCRIPT.parent / 'cache-deploy.sh').resolve())!r}\n"
            "CACHE_FRESH=()\nCACHE_START_BLOCKED=0\ncache_container_flags\n"
            'CACHE_FLAGS+=(--mount "type=bind,src=$CACHE_VOLUME,dst=/data/cache")\n'
            'CACHE_SCHEMA=$(cache_image_schema "$CACHE_IMAGE")\n'
            "rollback() {\n" + fail_stop + textwrap.dedent(rollback) + "\n}\n" + textwrap.dedent(launch)
        )

    def run_startup(self, scenario):
        env, java = self.prepare_startup(scenario)
        keys = ("DOCKER_HOST", "COMPOSE_PROJECT_NAME", "HOST_DATA_PATH", "DEPLOY_ROOT",
                "DEPLOY_CANDIDATE", "DEPLOY_PREVIOUS", "CACHE_VOLUME", "CACHE_IMAGE",
                "CACHE_SHA", "CACHE_RESERVE", "CACHE_MODE", "CACHE_MIGRATION_SECONDS",
                "CACHE_RESTORE_SECONDS", "PREV_JAVA_ID", "PREV_WORKER_ID",
                "REQUIRE_DASHBOARD_DB", "RELEASE_GUARD", "CANDIDATE_WORKER_MAY_HAVE_RUN",
                "DRAIN_TIMEOUT_SECONDS")
        command = ["sudo", "-n", "env", *(f"{key}={env[key]}" for key in keys),
                   "bash", "-e", "-o", "pipefail", "-c", self.startup_script(scenario)]
        result = subprocess.run(command, env=env,
                                capture_output=True, text=True, timeout=180)
        return result, env, java

    def assert_cache_preserved(self, env):
        output = self.docker(
            "run", "--rm", "--network", "none", "--user", "0:0", "--mount",
            f"type=bind,src={env['CACHE_VOLUME']},dst=/data/cache", env["CACHE_IMAGE"],
            "python", "-c", "import sqlite3; d=sqlite3.connect('/data/cache/messages.db'); "
            "print(d.execute('SELECT chat_id,msg_id,hex(data) FROM messages').fetchall())")
        self.assertEqual(output, "[(1, 7, '616263')]")

    def assert_running(self, name):
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", name), "running")

    def test_ambiguous_migration_cannot_start_either_worker(self):
        result, env, java = self.run_startup("uncertain")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("unresolved cache migration", result.stdout + result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", "telegram-export-worker"), "created")
        self.assertEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
        self.assert_running(java)
        self.assert_cache_preserved(env)

    def test_successful_start_keeps_candidate(self):
        result, env, java = self.run_startup("started")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assert_running("telegram-export-worker")
        self.assertEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
        self.assert_running(java)
        self.assert_cache_preserved(env)

    def test_real_legacy_cache_migration_preserves_rows(self):
        env, _ = self.prepare_startup("started")
        mount = f"type=bind,src={env['CACHE_VOLUME']},dst=/data/cache"
        self.docker("run", "--rm", "--network", "none", "--user", "999:999", "--mount", mount,
                    env["CACHE_IMAGE"], "python", "-c",
                    "import sqlite3; d=sqlite3.connect('/data/cache/messages.db'); "
                    "d.execute('PRAGMA journal_mode=DELETE'); d.execute('PRAGMA auto_vacuum=NONE'); "
                    "d.execute('VACUUM'); d.execute('PRAGMA journal_mode=WAL'); d.close()")
        worker = self.docker("create", "--network", "none", env["CACHE_IMAGE"], "sleep", "300")
        self.addCleanup(self.docker_cleanup, "rm", "-f", worker)
        output = subprocess.check_output(
            ["docker", "run", "--rm", "--network", "none", "--user", "999:999",
             "--mount", mount, "-e", "EXPORT_MIN_FREE_DISK_MB=512",
             env["CACHE_IMAGE"], "python", "-B", "cache_migration.py",
             env["CACHE_SHA"], worker, "60"], env=self.docker_env, text=True, timeout=90)
        self.assertEqual(json.loads(output.splitlines()[-1])["result"], "migrated")
        mode = self.docker("run", "--rm", "--network", "none", "--user", "999:999", "--mount", mount,
                           env["CACHE_IMAGE"], "python", "-c",
                           "import sqlite3; d=sqlite3.connect('/data/cache/messages.db'); "
                           "print(d.execute('PRAGMA auto_vacuum').fetchone()[0])")
        self.assertEqual(mode, "2")
        self.assert_cache_preserved(env)

    def test_create_failure_restores_old_images(self):
        result, env, java = self.run_startup("missing")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("python-worker could not be created", result.stdout + result.stderr)
        self.assertNotEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
        self.assert_running("telegram-export-java-bot")
        self.assert_running("telegram-export-worker")
        self.assert_cache_preserved(env)

    def test_failed_start_of_proven_never_started_candidate_restores_old_images(self):
        result, env, java = self.run_startup("created")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("python-worker could not start", result.stdout + result.stderr)
        self.assertNotEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
        self.assert_running("telegram-export-java-bot")
        self.assert_running("telegram-export-worker")
        self.assert_cache_preserved(env)

    def test_failed_java_stop_prevents_restore(self):
        result, env, java = self.run_startup("stop-failed")
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("rollback blocked", result.stdout + result.stderr)
        self.assertEqual(self.docker("inspect", "--format", "{{.Id}}", "telegram-export-java-bot"), java)
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", java), "running")
        self.assertEqual(self.docker("inspect", "--format", "{{.State.Status}}", "telegram-export-worker"), "created")
        self.assert_cache_preserved(env)

    def test_never_skips_queue_guard_when_candidate_may_have_run(self):
        env = self.redis_guard_env()
        self.docker("stop", self.worker)
        helper = (SCRIPT.parent / "production-compose.sh").resolve()
        created = self.docker("create", "--network", "none", "redis:7-alpine", "sleep", "300")
        self.addCleanup(self.docker_cleanup, "rm", "-f", created)
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        block = workflow.split("              if CANDIDATE_STATE=$(docker inspect", 1)[1]
        block = "if CANDIDATE_STATE=$(docker inspect" + block.split("\n              fi", 1)[0] + "\nfi\n"
        command = f'source "{helper}"\nCANDIDATE_WORKER_MAY_HAVE_RUN=1\n'
        command += textwrap.dedent(block) + 'printf "%s" "$CANDIDATE_WORKER_MAY_HAVE_RUN"\n'
        for worker, expected in ((self.worker, "1"), ("nonexistent-" + uuid.uuid4().hex, "1"), (created, "0")):
            with self.subTest(worker=worker):
                result = subprocess.run(["bash", "-ec", command],
                                        env=env | {"CANDIDATE_WORKER_ID": worker},
                                        capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout, expected)
        impossible = subprocess.run(
            ["bash", "-c", f'source "{helper}"; deployment_worker_never_started "$1"',
             "bash", "created 2026-01-01T00:00:00Z"], env=env, capture_output=True, text=True)
        self.assertNotEqual(impossible.returncode, 0)


class StatsSnapshotTests(unittest.TestCase):
    def test_stats_snapshot_distinguishes_missing_stream_from_redis_failure(self):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock"}
        env.pop("DOCKER_CONTEXT", None)

        def docker(*args):
            return subprocess.check_output(["docker", *args], env=env, text=True, timeout=30).strip()

        def cleanup(container):
            subprocess.run(["docker", "rm", "-f", container], env=env,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30, check=False)

        names = ("telegram-export-java-bot", "telegram-export-redis")
        self.assertFalse(set(names) & set(docker("ps", "-a", "--format", "{{.Names}}").splitlines()))
        docker("image", "inspect", "redis:7-alpine")
        java = docker("create", "--network", "none", "--name", names[0], "-e", "STATS_STREAM_KEY=stats:fixture",
                      "redis:7-alpine", "sleep", "300")
        self.addCleanup(cleanup, java)
        redis = docker("create", "--network", "none", "--name", names[1], "redis:7-alpine", "redis-server",
                       "--save", "", "--appendonly", "no")
        self.addCleanup(cleanup, redis)
        docker("start", java)
        docker("start", redis)
        deadline = time.monotonic() + 15
        while subprocess.run(["docker", "exec", redis, "redis-cli", "ping"], env=env,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            if time.monotonic() >= deadline:
                self.fail("Redis did not become ready")
            time.sleep(0.1)
        workflow = (SCRIPT.parent.parent / ".github/workflows/build.yml").read_text()
        start = workflow.index("            stats_snapshot() {")
        end = workflow.index("            stats_snapshot before-deploy", start)
        snapshot = textwrap.dedent(workflow[start:end])
        docker("exec", redis, "redis-cli", "XGROUP", "CREATE", "stats:fixture", "fixture-group", "0", "MKSTREAM")
        for scenario, expected, unexpected in (
            ("success", "fixture-group", "WARN:"),
            ("missing", "Stats stream not created yet", "WARN:"),
            ("auth", "WARN: Redis stats snapshot unavailable", "NOPERM"),
        ):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as work:
                if scenario == "missing":
                    docker("exec", redis, "redis-cli", "DEL", "stats:fixture")
                elif scenario == "auth":
                    docker("exec", redis, "redis-cli", "ACL", "SETUSER", "default", "-xinfo")
                result = subprocess.run(
                    ["bash", "-euc", snapshot + "\nstats_snapshot before-deploy\n"],
                    env=env | {"HOST_DATA_PATH": work}, capture_output=True, text=True, timeout=10,
                )
                output = result.stdout + result.stderr
                self.assertEqual(result.returncode, 0, output)
                self.assertIn(expected, output)
                self.assertNotIn(unexpected, output)


class RedisFenceIntegrationTest(DockerStack, unittest.TestCase):
    def check_recovery_queue(self, command, env):
        def guard(recover):
            result = subprocess.run([str(SCRIPT)], text=True, capture_output=True, timeout=5,
                                    env=env | {"CACHE_RECOVERY_WORKER": self.worker if recover else ""})
            return result.returncode == 0

        payload = '{"task_id":"waiting","user_id":42}'
        command("RPUSH", "telegram_export", payload)
        for key in ["job_json:waiting", "job_queue:waiting", "active_export:42"]:
            command("SET", key, "waiting", "EX", "3600")
        self.assertFalse(guard(False))
        self.docker("rm", "-f", self.worker)
        self.worker = self.docker("create", "--network", self.network, "--name", "telegram-export-worker",
                                  "redis:7-alpine", "sleep", "300")
        self.addCleanup(self.docker_cleanup, "rm", "-f", self.worker)
        env["CACHE_RECOVERY_WORKER"] = self.worker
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
        with tempfile.TemporaryDirectory():
            guard_env = self.redis_guard_env()

            def command(*args):
                return self.docker("exec", self.redis, "redis-cli", "-e", "--raw", *args)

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
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            worker_script = r"""
                trap 'touch /sync/stop-started; while [ ! -e /sync/allow-stop ]; do sleep .05; done; kill "$claim"; wait "$claim" || :; exit 0' TERM
                until redis-cli -h telegram-export-redis ping >/dev/null 2>&1; do sleep .05; done
                redis-cli -h telegram-export-redis BLMOVE telegram_export telegram_export_processing LEFT RIGHT 12 &
                claim=$!
                wait "$claim"
            """
            env = self.redis_guard_env(("-v", f"{work}:/sync", "-e", "REDISCLI_AUTH=synthetic-guard-test-only",
                                        "redis:7-alpine", "sh", "-c", worker_script))
            cli = ["docker", "exec", self.redis, "redis-cli", "-e", "--raw"]

            def command(*args):
                return subprocess.check_output(cli + list(args), env=env, text=True, timeout=3).strip()

            self.assertEqual(command("PING"), "PONG")
            self.wait_until(lambda: "cmd=blmove" in command("CLIENT", "LIST"))
            guard = subprocess.Popen([str(SCRIPT)], env=env, stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True)
            children = [guard]
            self.addCleanup(self.stop_children, children)
            self.wait_until(lambda: (folder / "stop-started").exists() or guard.poll() is not None)
            if guard.poll() is not None:
                self.fail(guard.communicate()[0])
            writer = subprocess.Popen(cli + ["RPUSH", "telegram_export", "synthetic-payload"],
                                      env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            children.insert(0, writer)
            with self.assertRaises(subprocess.TimeoutExpired):
                writer.wait(timeout=0.15)
            self.assertEqual(command("LLEN", "telegram_export"), "0")
            self.assertEqual(command("LLEN", "telegram_export_processing"), "0")
            (folder / "allow-stop").touch()
            output, _ = guard.communicate(timeout=10)
            self.assertEqual(guard.returncode, 0, output)
            self.assertEqual(writer.communicate(timeout=3)[0].strip(), "1")
            self.assertEqual(command("LRANGE", "telegram_export", "0", "-1"), "synthetic-payload")
            self.assertEqual(command("LLEN", "telegram_export_processing"), "0")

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
        docker("image", "inspect", "redis:7-alpine")
        network = docker("network", "create", "--internal", "queue-guard-test-" + uuid.uuid4().hex)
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
