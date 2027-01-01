"""Offline regression tests for CI workflows and rate limits."""

from pathlib import Path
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


class CacheEvidenceTests(unittest.TestCase):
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
            RELEASE_GUARD=queue_ttl
            queue_ttl() { [[ $1 == --cache-ttl ]] && echo "$QUEUE_TTL"; }
            cache_now() { echo 1120; }
            cache_set_deadline
            (( CACHE_END <= CACHE_BEGIN + $3 ))
            QUEUE_TTL=1440 cache_time_left 180
            if QUEUE_TTL=1439 cache_time_left 180; then exit 1; fi
            CACHE_JOB_LEFT=1589
            cache_set_deadline
            if QUEUE_TTL=3600 cache_time_left 180; then exit 1; fi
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
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "messages.db").write_bytes(b"x")
            (root / ".cache-trials").write_text("sha image 3:1:1,5:2:1,2:4:1\n")
            subprocess.run(["bash", "-euc", """
                source "$1/cache-deploy.sh"
                DEPLOY_CANDIDATE=$2 CACHE_VOLUME=$2 CACHE_SHA=sha CACHE_IMAGE=other CACHE_TRIALS=
                cache_time_left() { return 0; }
                if cache_calibrate; then exit 1; fi
                if cache_calibrate; then exit 1; fi
                CACHE_IMAGE=image
                cache_calibrate
                CACHE_SHA=other
                if cache_calibrate; then exit 1; fi
            """, "bash", OPS, root], check=True)

    def test_auto_trials_require_complete_matching_release_and_cover_wal(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "messages.db").write_bytes(bytes(1048576))
            (root / "messages.db-wal").touch()
            evidence = root / ".cache-trials"
            for record, ok in [("sha image 3:1:1,5:2:1,2:4:1", True),
                               ("sha old 3:1:1,5:2:1,2:4:1", False),
                               ("old image 3:1:1,5:2:1,2:4:1", False),
                               ("sha image 3:1:1,5:2:1", False)]:
                evidence.write_text(record + "\n")
                self.assertEqual(self.calibrated(root), ok, record)
            evidence.write_text("sha image 3:1:1,5:2:1,2:4:1\n")
            (root / "messages.db-wal").write_bytes(b"x")
            self.assertFalse(self.calibrated(root))

    def calibrated(self, root):
        result = subprocess.run(["bash", "-euc", """
            source "$1/cache-deploy.sh"
            DEPLOY_CANDIDATE=$2 CACHE_VOLUME=$2 CACHE_SHA=sha CACHE_IMAGE=image CACHE_TRIALS=
            cache_time_left() { return 0; }
            cache_calibrate
            [[ $CACHE_MIGRATION_SECONDS == 7 && $CACHE_RESTORE_SECONDS == 6 ]]
        """, "bash", OPS, root])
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
        for status, started, recover, calls in (
            ("429", False, True, 2),
            ("503", False, False, 3),
            ("403", False, False, 1),
            ("429", True, False, 1),
            ("compile", False, False, 1),
        ):
            with self.subTest(status=status, started=started), tempfile.TemporaryDirectory() as tmp:
                if started:
                    Path(tmp, "target", "surefire-reports").mkdir(parents=True)
                for command, script in {
                    "sleep": "exit 0",
                    "mvn": """
echo "$@" >>calls
if [ "$RECOVER" = True ] && [ "$(wc -l <calls)" -gt 1 ]; then exit 0; fi
if [ "$STATUS" = compile ]; then echo '[ERROR] Compilation failure'; exit 1; fi
echo "[ERROR] Could not transfer artifact a:b from/to central (url): status code: $STATUS, reason"
exit 1
""",
                }.items():
                    stub = Path(tmp, command)
                    stub.write_text("#!/bin/sh\n" + script)
                    stub.chmod(0o700)
                result = subprocess.run(
                    ["bash", OPS / "maven-package.sh", "-DskipTests", "-q"], cwd=tmp,
                    env={**os.environ, "PATH": tmp + os.pathsep + os.environ["PATH"],
                         "RECOVER": str(recover), "STATUS": status},
                    capture_output=True, text=True,
                )
                self.assertEqual(result.returncode, 0 if recover else 1, result.stderr)
                self.assertEqual(Path(tmp, "calls").read_text().splitlines(), ["-B package -DskipTests -q"] * calls)

    def test_package_requires_translation_report_for_test_builds(self):
        suite = "com.tcleaner.bot.BotTranslationCompletenessTest"
        with tempfile.TemporaryDirectory() as tmp:
            maven = Path(tmp, "mvn")
            maven.write_text("#!/bin/sh\nexit 0\n")
            maven.chmod(0o700)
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
                        ["bash", OPS / "maven-package.sh", *options], cwd=tmp,
                        env={**os.environ, "PATH": tmp + os.pathsep + os.environ["PATH"]},
                        capture_output=True, text=True,
                    )
                    self.assertEqual(result.returncode, expected, result.stderr)


if __name__ == "__main__":
    unittest.main()
