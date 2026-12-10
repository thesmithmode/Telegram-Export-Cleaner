#!/usr/bin/env python3
"""Offline regression tests for production compose selection and preflight."""
import os
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


LIBRARY = Path(__file__).with_name("production-compose.sh")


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
                    echo '{"services":{"java-bot":{"image":"example:old"},"redis":{"image":"redis:7"}}}'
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
