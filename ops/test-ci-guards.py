"""Offline regression tests for CI workflows and rate limits."""

from pathlib import Path
from contextlib import contextmanager
import http.client
import socket
import threading
import time
import os
import re
import subprocess
import sys
import tempfile
import unittest


OPS = Path(__file__).resolve().parent
REASON = "Z.ai overload (HTTP 429, code 1305) persisted after retries"
ABORT = "org.opentest4j.TestAbortedException"
TRACE = f'<skipped type="{ABORT}"><![CDATA[{ABORT}: {REASON}\n\tat test()]]></skipped>'


class LocalMavenRepository:
    """A real loopback nginx repository with an optional occupied connection."""

    def __init__(self, root, status, parent, child):
        self.root = root
        repository = root / "served"
        parent_path = repository / "local/test/parent/1/parent-1.pom"
        parent_path.parent.mkdir(parents=True)
        if status == 403:
            parent_path.mkdir()
        else:
            parent_path.write_bytes(parent)
        (repository / "hold").write_bytes(b"x" * 65536)
        (root / "pom.xml").write_text(child if status else "<invalid")
        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            self.port = reservation.getsockname()[1]
        self.access_log = root / "access.log"
        self.config = root / "nginx.conf"
        self.config.write_text(
            f"pid {root / 'nginx.pid'}; error_log {root / 'error.log'};\n"
            "events { worker_connections 64; }\n"
            "http { limit_conn_zone $binary_remote_addr zone=per_client:1m;\n"
            'map $status $retry_after { default ""; 429 1; 503 1; }\n'
            "add_header Retry-After $retry_after always;\n"
            "log_format evidence '$status $uri $msec';\n"
            f"access_log {self.access_log} evidence;\n"
            f"server {{ listen 127.0.0.1:{self.port}; root {repository}; "
            f"limit_conn per_client 1; limit_conn_status {status if status in (429, 503) else 503}; "
            # Only the body must stay in flight for the duration of Maven's retries.
            "location = /hold { limit_rate_after 4k; limit_rate 128; } } }\n"
        )
        self.settings = root / "settings.xml"
        self.settings.write_text(
            '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">'
            '<mirrors><mirror><id>central</id><mirrorOf>*</mirrorOf>'
            f'<url>http://127.0.0.1:{self.port}/</url>'
            '</mirror></mirrors></settings>'
        )
        self.held = None
        self.response = None
        self.release_thread = None
        self.stop = threading.Event()

    def __enter__(self):
        self.nginx = subprocess.Popen(["nginx", "-p", str(self.root), "-c", str(self.config),
                                       "-g", "daemon off;"], stdout=subprocess.DEVNULL,
                                      stderr=subprocess.PIPE, text=True)
        try:
            self.wait_ready()
        except BaseException:
            self.__exit__(None, None, None)
            raise
        return self

    def wait_ready(self):
        deadline = time.monotonic() + 10
        while True:
            if self.nginx.poll() is not None:
                raise RuntimeError(f"nginx failed to start: {self.nginx.stderr.read()}")
            try:
                probe = socket.create_connection(("127.0.0.1", self.port), timeout=1)
                probe.close()
                return
            except OSError:
                if time.monotonic() >= deadline:
                    raise TimeoutError("nginx did not start")
                time.sleep(0.05)

    def hold_connection(self, recover):
        self.held = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        self.held.request("GET", "/hold")
        self.response = self.held.getresponse()
        if self.response.status != 200:
            raise RuntimeError(f"could not occupy nginx connection: {self.response.status}")
        if recover:
            self.release_thread = threading.Thread(target=self.release_after_rejection, daemon=True)
            self.release_thread.start()

    def release_after_rejection(self):
        while not self.stop.wait(0.05):
            # Keep throttling through Maven's own retries until the wrapper backs off.
            trace = self.root / "wrapper.trace"
            if trace.exists() and "+ sleep 15\n" in trace.read_text():
                self.response.close()
                self.held.close()
                return

    def __exit__(self, *_):
        self.stop.set()
        if self.release_thread:
            self.release_thread.join(timeout=5)
        if self.response:
            self.response.close()
        if self.held:
            self.held.close()
        if self.nginx.poll() is None:
            self.nginx.terminate()
        self.nginx.wait(timeout=10)
        self.nginx.stderr.close()


class CacheEvidenceTests(unittest.TestCase):
    @contextmanager
    def queue_guard(self):
        self.assertEqual(os.environ.get("GITHUB_ACTIONS"), "true")
        self.assertEqual(os.environ.get("GUARD_RUNNER"), "github-hosted")
        env = os.environ | {"DOCKER_HOST": "unix:///var/run/docker.sock"}
        env.pop("DOCKER_CONTEXT", None)
        docker = lambda *args: subprocess.check_output(["docker", *args], env=env, text=True, timeout=30).strip()
        self.assertNotIn("telegram-export-redis", docker("ps", "-a", "--format", "{{.Names}}").splitlines())
        docker("image", "inspect", "redis:7-alpine")
        container = docker("create", "--network", "none", "--name", "telegram-export-redis",
                           "redis:7-alpine", "redis-server", "--save", "", "--appendonly", "no")
        try:
            docker("start", container)
            deadline = time.monotonic() + 15
            while subprocess.run(["docker", "exec", container, "redis-cli", "ping"], env=env,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
                if time.monotonic() >= deadline:
                    self.fail("Redis did not become ready")
                time.sleep(0.1)
            yield env
        finally:
            subprocess.run(["docker", "rm", "-f", container], env=env, timeout=30, check=False,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def test_release_deadline_counts_preparation_and_respects_queue_and_job(self):
        workflow = (OPS.parent / ".github/workflows/build.yml").read_text()
        deploy = workflow.split("name: Deploy to Production", 1)[1]
        job = int(re.search(r"timeout-minutes: (\d+)", deploy)[1]) * 60
        rehearsal, ssh = [int(m) * 60 for m in re.findall(r"command_timeout: (\d+)m", deploy)]
        self.assertIn(f"CACHE_JOB_LEFT=$(({job} + CACHE_JOB_START", deploy)
        subprocess.run(["bash", "-euc", """
            source "$1/production-compose.sh"
            source "$1/cache-deploy.sh"
            CACHE_BEGIN=1000 CACHE_JOB_LEFT=$2 CACHE_MIGRATION_SECONDS=180 CACHE_RESTORE_SECONDS=60
            cache_set_deadline
            (( CACHE_END <= CACHE_BEGIN + $3 ))
            deployment_cache_budget "$((CACHE_END - 1120))" 1440 180 0
            if deployment_cache_budget "$((CACHE_END - 1120))" 1439 180 0; then exit 1; fi
            CACHE_JOB_LEFT=1589
            cache_set_deadline
            if deployment_cache_budget "$((CACHE_END - 1120))" 3600 180 0; then exit 1; fi
        """, "bash", OPS, str(job - rehearsal - 120), str(ssh)], check=True)

    def test_failed_trial_preserves_timeout_without_parsing_partial_output(self):
        result = subprocess.run(["bash", "-euc", """
            source "$1/cache-trials.sh"
            CACHE_FLAGS=() CACHE_IMAGE=image CACHE_SHA=sha DEPLOY_CANDIDATE=$1/..
            docker() {
                echo '{"phase":"preparing","step":"backup"}'
                echo 'TimeoutError: budget' >&2
                return 1
            }
            cache_trial_result /unused 1082
        """, "bash", OPS], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        self.assertIn("TimeoutError: budget", result.stderr)
        self.assertNotIn("KeyError", result.stderr)

    def test_regular_release_blocks_unfinished_migration_before_drain(self):
        result = subprocess.run(["bash", "-euc", """
            source "$1/cache-deploy.sh"
            unset CACHE_POLICY
            cache_prepare() { CACHE_MODE=pending CACHE_VOLUME=/unused; }
            cache_calibrate() { return 0; }
            deployment_cache_preflight
        """, "bash", OPS], capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("migration requires explicit release", result.stderr)

    def test_retry_revalidates_automatic_trials_for_each_image(self):
        with self.queue_guard() as env, tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "messages.db").write_bytes(b"x")
            (root / ".cache-trials").write_text("sha image 3:1:1,5:2:1,2:4:1\n")
            subprocess.run(["bash", "-euc", """
                source "$1/cache-deploy.sh"
                source "$1/production-compose.sh"
                DEPLOY_CANDIDATE=$2 CACHE_VOLUME=$2 CACHE_SHA=sha CACHE_IMAGE=other CACHE_TRIALS=
                RELEASE_GUARD=$1/release-queue-guard.sh
                CACHE_END=$(($(cache_now) + 3000))
                if cache_calibrate; then exit 1; fi
                if cache_calibrate; then exit 1; fi
                CACHE_IMAGE=image
                cache_calibrate
                CACHE_SHA=other
                if cache_calibrate; then exit 1; fi
            """, "bash", OPS, root], check=True, env=env)

    def test_auto_trials_require_complete_matching_release_and_cover_wal(self):
        with self.queue_guard() as env, tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "messages.db").write_bytes(bytes(1048576))
            (root / "messages.db-wal").touch()
            evidence = root / ".cache-trials"
            for record, ok in [("sha image 3:1:1,5:2:1,2:4:1", True),
                               ("sha old 3:1:1,5:2:1,2:4:1", False),
                               ("old image 3:1:1,5:2:1,2:4:1", False),
                               ("sha image 3:1:1,5:2:1", False)]:
                evidence.write_text(record + "\n")
                self.assertEqual(self.calibrated(root, env), ok, record)
            evidence.write_text("sha image 3:1:1,5:2:1,2:4:1\n")
            (root / "messages.db-wal").write_bytes(b"x")
            self.assertFalse(self.calibrated(root, env))

    def calibrated(self, root, env):
        result = subprocess.run(["bash", "-euc", """
            source "$1/cache-deploy.sh"
            source "$1/production-compose.sh"
            DEPLOY_CANDIDATE=$2 CACHE_VOLUME=$2 CACHE_SHA=sha CACHE_IMAGE=image CACHE_TRIALS=
            RELEASE_GUARD=$1/release-queue-guard.sh
            CACHE_END=$(($(cache_now) + 3000))
            cache_calibrate
            [[ $CACHE_MIGRATION_SECONDS == 7 && $CACHE_RESTORE_SECONDS == 6 ]]
        """, "bash", OPS, root], env=env)
        return result.returncode == 0

    def test_measurement_precedes_offline_budget_and_drain(self):
        workflow = (OPS.parent / ".github/workflows/build.yml").read_text()
        self.assertLess(workflow.index("cache_measure_release"), workflow.index("Bound offline work"))
        self.assertLess(workflow.index("Bound offline work"), workflow.index("deployment_cache_preflight"))

    def test_rehearsal_uses_release_baseline_and_real_command(self):
        script = (OPS / "check-cache-image.sh").read_text() + (OPS / "cache-trial.py").read_text()
        self.assertIn("git rev-parse refs/remotes/origin/main", script)
        self.assertIn("cache_migration.py", script)
        self.assertIn("--preflight", script)
        self.assertIn("restore_seconds", script)
        self.assertIn("peak_extra_bytes", script)
        self.assertLess(script.index("watcher.start()"), script.index("m.migrate("))
        self.assertGreater(script.index("watcher.join()"), script.index("process.communicate()"))

    @unittest.skipUnless(sys.platform == "linux", "cache image uses Linux")
    def test_rehearsal_counts_unlinked_temporary_files_once(self):
        script = (OPS / "check-cache-image.sh").read_text() + (OPS / "cache-trial.py").read_text()
        sample = "def allocated():" + script.split("def allocated():", 1)[1].split("baseline = allocated()", 1)[0]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "messages.db"
            path.touch()
            scope = dict(path=path, Path=Path, os=os, child=None)
            exec(sample, scope)
            allocated = scope["allocated"]
            before = allocated()
            with tempfile.TemporaryFile(dir=tmp) as scratch:
                scratch.write(bytes(65536))
                scratch.flush()
                with os.fdopen(os.dup(scratch.fileno()), "rb"):
                    self.assertEqual(allocated() - before, os.fstat(scratch.fileno()).st_blocks * 512)
            self.assertEqual(allocated(), before)

    def test_require_exact_completed_phases(self):
        from cache_test_gate import complete
        phases = [["setup", "passed"], ["call", "passed"], ["teardown", "passed"]]
        self.assertTrue(complete({"case"}, {"case": phases}))
        for invalid in [None, {}, [], {"case": phases[:-1]}, {"other": phases},
                        {"case": phases * 2}, {"case": phases[::-1]}]:
            self.assertFalse(complete({"case"}, invalid))
        for status in ("skipped", "failed", "xfail", "xpass"):
            self.assertFalse(complete({"case"}, {"case": [phases[0], ["call", status], phases[2]]}))

    def test_both_pipelines_require_image_rehearsal(self):
        for name in ("ci", "build"):
            workflow = (OPS.parent / f".github/workflows/{name}.yml").read_text()
            self.assertLess(workflow.index("bash ops/check-cache-image.sh"),
                            workflow.index("Start exact Java and Python images"))
        python = (OPS.parent / ".github/workflows/python-tests.yml").read_text()
        self.assertEqual(python.count("-p ops.cache_test_gate"), 2)
        self.assertIn("tests/test_cache_migration.py", python)


class CiGuards(unittest.TestCase):
    def test_native_redis_jobs_use_ubuntu_with_redis_seven(self):
        for name in ("python-tests", "ci", "build"):
            workflow = (OPS.parent / f".github/workflows/{name}.yml").read_text()
            jobs = re.split(r"(?m)^  [\w-]+:\s*$", workflow)
            native = [job for job in jobs if "apt-get install -y redis-server" in job]
            self.assertTrue(native, name)
            for job in native:
                with self.subTest(workflow=name, job=job.splitlines()[:2]):
                    self.assertRegex(job, r"(?m)^    runs-on: ubuntu-24[.]04$")
                    self.assertIn("redis-server --version | grep -Eq 'v=7[.]'", job)

    def test_third_party_actions_are_pinned_to_commits(self):
        workflows = OPS.parent / ".github/workflows"
        unpinned = []
        for path in workflows.glob("*.y*ml"):
            for line in path.read_text().splitlines():
                match = re.match(r"""^\s*(?:-\s*)?uses:\s*['"]?([^\s'"#]+)""", line)
                if match and not match[1].startswith(("actions/", "./")):
                    if not re.fullmatch(r".+@[0-9a-f]{40}", match[1]):
                        unpinned.append((path.name, match[1]))
        self.assertEqual(unpinned, [])

    def test_only_zai_uses_live_credentials(self):
        workflows = OPS.parent / ".github/workflows"
        for name in ("api-live.yml", "ci.yml", "build.yml"):
            workflow = (workflows / name).read_text()
            self.assertNotIn("openrouter", workflow.lower())
            self.assertIn("ZAI_API_KEY", workflow)
        live = (workflows / "api-live.yml").read_text()
        self.assertIn("-Dtest=ZaiLiveSmokeTest", live)
        self.assertIn("check-java-tests.py ZaiLiveSmokeTest", live)

    def test_worker_test_modules_are_in_ci(self):
        workflow = (OPS.parent / ".github/workflows/python-tests.yml").read_text()
        tests = (OPS.parent / "export-worker/tests").glob("test_*.py")
        self.assertEqual([p.name for p in tests if f"tests/{p.name}" not in workflow], [])

    def test_migration_reports_must_exist_and_have_no_skips(self):
        for count_drift, drift, recovery, expected in (
            (2, None, 6, 1), (1, 0, 6, 1), (2, 1, 6, 1), (2, 0, 5, 1), (2, 0, 6, 0)
        ):
            with self.subTest(count=count_drift, drift=drift, recovery=recovery), tempfile.TemporaryDirectory() as tmp:
                reports = Path(tmp, "target", "surefire-reports")
                reports.mkdir(parents=True)
                for suite, count, skips in (("LiquibaseDriftGateTest", count_drift, drift), ("RecapRedeployTest", recovery, 0)):
                    if skips is not None:
                        name = f"com.tcleaner.dashboard.migration.{suite}"
                        (reports / f"TEST-{name}.xml").write_text(
                            f'<testsuite name="{name}" tests="{count}" skipped="{skips}" failures="0" errors="0"/>'
                        )
                result = subprocess.run([sys.executable, OPS / "check-java-tests.py", "migration"],
                                        cwd=tmp, capture_output=True, text=True)
                self.assertEqual(result.returncode, expected, result.stderr)

    def test_only_known_zai_outages_warn_on_release_branches(self):
        for ref, skip, allowed in (
            ("dev", TRACE, True),
            ("dev", f'<skipped message="{REASON}"/>', True),
            ("main", TRACE, True),
            ("main", f'<skipped message="{REASON}"/>', True),
            ("main", TRACE.replace(REASON, "Z.ai timeout persisted after retry"), True),
            ("dev", TRACE.replace(REASON, "Z.ai timeout persisted after retry"), True),
            ("main", TRACE.replace(REASON, "Z.ai service overloaded after retries"), True),
            ("main", TRACE.replace("1305", "1302"), False),
            ("main", "<skipped/>", False),
            ("feature", TRACE, False),
            ("dev", TRACE.replace("1305", "1302"), False),
            ("dev", TRACE.replace("CDATA[", "CDATA[other cause\\n"), False),
            ("dev", "<skipped/>", False),
        ):
            with self.subTest(ref=ref, skip=skip), tempfile.TemporaryDirectory() as tmp:
                suite = "ZaiLiveSmokeTest"
                name = f"com.tcleaner.ai.{suite}"
                reports = Path(tmp, "target", "surefire-reports")
                reports.mkdir(parents=True)
                (reports / f"TEST-{name}.xml").write_text(
                    f'<testsuite name="{name}" tests="1" skipped="1" failures="0" errors="0">'
                    f'<testcase>{skip}</testcase></testsuite>'
                )
                result = subprocess.run(
                    [sys.executable, OPS / "check-java-tests.py", suite], cwd=tmp,
                    env={**os.environ, "GITHUB_REF": f"refs/heads/{ref}"}, capture_output=True, text=True,
                )
                self.assertEqual(result.returncode, 0 if allowed else 1, result.stderr)
                self.assertEqual("::warning::" in result.stdout, allowed)

    def test_package_retries_only_transient_central_errors_before_tests(self):
        parent = (b'<project xmlns="http://maven.apache.org/POM/4.0.0">'
                  b'<modelVersion>4.0.0</modelVersion><groupId>local.test</groupId>'
                  b'<artifactId>parent</artifactId><version>1</version>'
                  b'<packaging>pom</packaging></project>')
        child = ('<project xmlns="http://maven.apache.org/POM/4.0.0">'
                 '<modelVersion>4.0.0</modelVersion><parent><groupId>local.test</groupId>'
                 '<artifactId>parent</artifactId><version>1</version><relativePath/>'
                 '</parent><artifactId>child</artifactId><packaging>pom</packaging></project>')
        for status, started, recover, calls in (
            (429, False, True, 2),
            (503, False, False, 3),
            (403, False, False, 1),
            (429, True, False, 1),
            (None, False, False, 1),
        ):
            with self.subTest(status=status, started=started), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                if started:
                    (root / "target" / "surefire-reports").mkdir(parents=True)
                env = {key: value for key, value in os.environ.items()
                       if not key.lower().endswith("_proxy") and key not in
                       ("MAVEN_OPTS", "MAVEN_ARGS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
                with LocalMavenRepository(root, status, parent, child) as repository:
                    if status in (429, 503):
                        start = time.monotonic()
                        repository.hold_connection(recover)
                        self.assertLess(time.monotonic() - start, 5, "nginx throttled the response headers")
                    trace = root / "wrapper.trace"
                    with trace.open("w") as stderr:
                        result = subprocess.run(
                            ["bash", "-x", OPS / "maven-package.sh", "-U", "-s", str(repository.settings),
                             "-gs", str(repository.settings), "-Djava.net.useSystemProxies=false",
                             f"-Dmaven.repo.local={root / 'repository'}", "-DskipTests"],
                            cwd=root, env=env, stdout=subprocess.PIPE, stderr=stderr, text=True, timeout=180,
                        )
                    self.assertEqual(result.returncode, 0 if recover else 1, result.stdout + trace.read_text())
                    self.assertEqual(re.findall(r"^\+ sleep (\d+)$", trace.read_text(), re.MULTILINE),
                                     ["0", "15", "45"][:calls])
                    self.assertEqual(result.stdout.count("Scanning for projects..."), calls, result.stdout)
                    lines = repository.access_log.read_text().splitlines() if repository.access_log.exists() else []
                    self.check_retry_requests(lines, status, recover, calls)

    def check_retry_requests(self, lines, status, recover, calls):
        attempts = [(int(code), float(timestamp)) for code, path, timestamp in
                    (line.split() for line in lines) if path == "/local/test/parent/1/parent-1.pom"]
        if status in (429, 503):
            self.check_maven_backoff(attempts, status, recover, calls)
        elif status == 403:
            self.assertTrue(any(line.startswith("403 /local/test/parent/1/parent-1.pom/")
                                for line in lines), lines)
        else:
            self.assertFalse(lines)

    def check_maven_backoff(self, attempts, status, recover, calls):
        groups = []
        for code, timestamp in attempts:
            if not groups or timestamp - groups[-1][-1][1] >= 15:
                groups.append([])
            groups[-1].append((code, timestamp))
        self.assertEqual(len(groups), calls, attempts)
        for index, group in enumerate(groups):
            if index:
                self.assertGreaterEqual(group[0][1] - groups[index - 1][-1][1], (15, 45)[index - 1])
            codes = [code for code, _ in group]
            if recover and index == calls - 1:
                self.assertEqual(codes, [200])
            else:
                self.assertLessEqual(len(codes), 4)
                self.assertEqual(set(codes), {status})

    def test_retry_classifier_rejects_compilation_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "maven.log"
            for output, expected in (
                ("[ERROR] Compilation failure", 1),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): HTTP Status: 503", 0),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): HTTP Status: 403", 1),
                ("[ERROR] Could not transfer artifact a:b from/to other (url): HTTP Status: 503", 1),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): status code: 403, reason", 1),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): status code: 429, reason", 0),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): status code: 502, reason", 0),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): status code: 503, reason", 0),
                ("[ERROR] Could not transfer artifact a:b from/to central (url): status code: 504, reason", 0),
            ):
                with self.subTest(output=output):
                    log.write_text(output + "\n")
                    result = subprocess.run(
                        ["bash", "-c", 'source "$1"; maven_is_transient_central_error "$2"',
                         "_", OPS / "maven-package.sh", log], capture_output=True, text=True,
                    )
                    self.assertEqual(result.returncode, expected, result.stderr)

    def test_package_requires_translation_report_for_test_builds(self):
        suite = "com.tcleaner.bot.BotTranslationCompletenessTest"
        with tempfile.TemporaryDirectory() as tmp:
            Path(tmp, "pom.xml").write_text(
                '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                '<modelVersion>4.0.0</modelVersion><groupId>test</groupId>'
                '<artifactId>translation-report</artifactId><version>1</version>'
                '<packaging>pom</packaging></project>'
            )
            reports = Path(tmp, "target", "surefire-reports")
            reports.mkdir(parents=True)
            report = reports / f"TEST-{suite}.xml"
            for skipped, failures, options, expected in (
                (None, None, [], 1),
                (None, None, ["-DskipTests"], 0),
                (1, 0, [], 1),
                (0, 1, [], 1),
                (0, 0, [], 0),
            ):
                with self.subTest(skipped=skipped, failures=failures, options=options):
                    if skipped is not None:
                        report.write_text(
                            f'<testsuite name="{suite}" tests="21" skipped="{skipped}" '
                            f'failures="{failures}" errors="0"/>'
                        )
                    result = subprocess.run(
                        ["bash", OPS / "maven-package.sh", "-o",
                         f"-Dmaven.repo.local={tmp}/repository", *options], cwd=tmp,
                        capture_output=True, text=True,
                    )
                    self.assertEqual(result.returncode, expected, result.stderr)


if __name__ == "__main__":
    unittest.main()
