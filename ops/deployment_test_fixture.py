"""Isolated Docker Compose projects for deployment regression tests."""
import json
import os
import subprocess
import tempfile
import time
import uuid
from pathlib import Path


LIBRARY = Path(__file__).resolve().with_name("production-compose.sh")


class ComposeFixture:
    def __init__(self, test, *, previous_link=False, invalid_candidate=False):
        self.test = test
        self.temporary = tempfile.TemporaryDirectory()
        test.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name) / "deploy"
        self.candidate = self.root / ".candidate"
        self.previous = self.root / "releases" / "old"
        self.candidate.mkdir(parents=True)
        self.previous.mkdir(parents=True)
        self.project = "deploytest" + uuid.uuid4().hex
        self.env = os.environ | {"DEPLOY_ROOT": str(self.root),
                                 "DEPLOY_CANDIDATE": str(self.candidate),
                                 "COMPOSE_PROJECT_NAME": self.project}
        for directory, value in ((self.root, "previous"), (self.candidate, "candidate"),
                                 (self.previous, "promoted-previous")):
            self.write_release(directory, value)
        if invalid_candidate:
            (self.candidate / "docker-compose.prod.yml").write_text("services: [invalid\n")
        if previous_link:
            (self.root / ".production-current").symlink_to(self.previous, target_is_directory=True)
        test.addCleanup(self.cleanup)

    @staticmethod
    def write_release(directory, release):
        service = {"image": "python:3.11-slim", "network_mode": "none",
                   "command": ["sleep", "300"],
                   "environment": {"RELEASE": release, "TAG": "${IMAGE_TAG}"},
                   "volumes": ["./project-data:/fixture"]}
        services = {name: dict(service) for name in ("app", "java-bot", "python-worker")}
        services["java-bot"]["container_name"] = "telegram-export-java-bot"
        services["python-worker"]["container_name"] = "telegram-export-worker"
        (directory / "docker-compose.prod.yml").write_text(json.dumps({"services": services}))
        (directory / ".env").write_text(f"IMAGE_TAG={release}\n")

    def run(self, commands, *, preflight=True, extra_env=None, root=False):
        script = f'set -eo pipefail\nsource "{LIBRARY}"\nsource "{LIBRARY.with_name("cache-deploy.sh")}"\n'
        if preflight:
            script += "deployment_preflight\n"
        environment = self.env | (extra_env or {})
        command = ["bash", "-c", script + commands]
        if root:
            keys = {"DEPLOY_ROOT", "DEPLOY_CANDIDATE", "COMPOSE_PROJECT_NAME", "DOCKER_HOST"}
            keys.update(extra_env or {})
            command = ["sudo", "-n", "env", *(f"{key}={environment[key]}" for key in sorted(keys)
                                               if key in environment), *command]
        return subprocess.run(command, cwd=self.root, env=environment, capture_output=True,
                              text=True, timeout=240)

    def start_guard_stack(self, worker_image=None, worker_started=True):
        names = subprocess.check_output(["docker", "ps", "-a", "--format", "{{.Names}}"], text=True).splitlines()
        self.test.assertFalse({"telegram-export-java-bot", "telegram-export-worker",
                               "telegram-export-redis"} & set(names))
        for directory in (self.root, self.candidate):
            with (directory / ".env").open("a") as env_file:
                env_file.write("AI_MASTER_KEY=fixture-key\n")
            path = directory / "docker-compose.prod.yml"
            config = json.loads(path.read_text())
            for service in config["services"].values():
                service.pop("network_mode")
                service["networks"] = ["private"]
            if worker_image:
                config["services"]["python-worker"]["image"] = worker_image
            config["services"]["redis"] = {"image": "redis:7-alpine", "container_name": "telegram-export-redis",
                                           "command": ["redis-server", "--save", "", "--appendonly", "no"],
                                           "networks": ["private"]}
            config["networks"] = {"private": {"internal": True}}
            path.write_text(json.dumps(config))
        workers = "java-bot python-worker redis" if worker_started else "java-bot redis"
        result = self.run("candidate_compose up -d --no-deps " + workers)
        if not worker_started and result.returncode == 0:
            result = self.run("candidate_compose up -d --no-deps --no-start python-worker")
        self.test.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        deadline = time.monotonic() + 15
        while subprocess.run(["docker", "exec", "telegram-export-redis", "redis-cli", "ping"],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            if time.monotonic() >= deadline:
                self.test.fail("Redis did not become ready")
            time.sleep(0.05)

    def cleanup(self):
        result = subprocess.run(["docker", "ps", "-aq", "--filter",
                                 "label=com.docker.compose.project=" + self.project],
                                capture_output=True, text=True, check=True, timeout=30)
        ids = result.stdout.splitlines()
        if ids:
            subprocess.run(["docker", "rm", "-f", *ids], check=True,
                           stdout=subprocess.DEVNULL, timeout=30)
        networks = subprocess.run(["docker", "network", "ls", "-q", "--filter",
                                   "label=com.docker.compose.project=" + self.project],
                                  capture_output=True, text=True, check=True, timeout=30).stdout.splitlines()
        if networks:
            subprocess.run(["docker", "network", "rm", *networks], check=True,
                           stdout=subprocess.DEVNULL, timeout=30)
