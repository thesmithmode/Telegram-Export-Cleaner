"""Offline publication guard regression tests, with synthetic fixtures only."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest

GUARD = Path(__file__).resolve().with_name("check-public-files.py")
# A test launched by a hook must never use the caller's index or object store.
ENV = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}


class PublicFilesTest(unittest.TestCase):
    def test_docker_context_excludes_agent_instructions(self):
        root = GUARD.parent.parent
        for path in (root / ".dockerignore", root / "export-worker/.dockerignore"):
            with self.subTest(path=path):
                rules = set(path.read_text().splitlines())
                for name in ("AGENTS.md", "agents.local.md", "CLAUDE.md", "QWEN.md",
                             "GEMINI.md", "MEMORY.md", "opencode.json", ".cursorrules"):
                    self.assertIn(f"**/{name}", rules)

    def test_index(self):
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                subprocess.run(["git", *args], cwd=repo, env=ENV, check=True, capture_output=True)

            def verify(block):
                result = subprocess.run([sys.executable, GUARD], cwd=repo, env=ENV, capture_output=True)
                self.assertEqual(result.returncode, int(block), result.stderr)
                if block:
                    self.assertIn(b"Blocked", result.stderr)
                    self.assertNotIn(b"fixture", result.stderr)

            git("init", "-q")
            for name in ("AGENTS.md", ".env.example", "benchmarks/bench_dashboard.py"):
                path = Path(repo, name)
                path.parent.mkdir(exist_ok=True)
                path.write_bytes(b"fixture")
                git("add", "-f", name)
            verify(False)
            example = Path(repo, ".env.example")
            for entry in (b"REDIS_PASSWORD=fixture", b"RECAP_OPENAI_API_KEY=fixture",
                          b"API_KEY=fixture", b"PASSWORD=fixture", b"SECRET=fixture",
                          b"export OPENROUTER_API_KEY=fixture", b"ZAI_API_KEY=fixture",
                          b"\xef\xbb\xbfJAVA_API_KEY=fixture", b"'REDIS_PASSWORD'=fixture"):
                with self.subTest(entry=entry):
                    example.write_bytes(entry)
                    git("add", ".env.example")
                    verify(True)
            example.write_bytes(b"REDIS_PASSWORD=")
            git("add", ".env.example")
            verify(False)
            for name in (".codex/hooks.json", "nested/.claude/data", ".serena/x",
                         "rollout-fixture.jsonl", ".npmrc", ".netrc", "vault.receipt-123.tmp",
                         ".git-credentials", "cache/file", "dashboard/local", "backup.7z",
                         "nested/AGENTS.md", ".claude.json", "memory_summary.md",
                         "memories/extensions/notes.md", "rollout_summaries/run.md", ".envrc",
                         ".memory/daily/report", ".aws/credentials", ".env.backup",
                         "Контекст теста/a", "state.session-journal", "test.db-wal",
                         "temp.log", "dashboard.db.receipt-123", "ChatExport_2025/output",
                         ".agent-memory/notes", ".autoresearch/results", ".kilofiles/db", "ChatExport_2025/messages2.html", "agent-memory/notes"):
                path = Path(repo, name)
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"fixture")
                git("add", "-f", name)
                verify(True)
                git("rm", "--cached", "-q", "--", name)
            for data in (b'SQLite format 3\0', b'{"messages":[{"from_id":"fixture"}]}',
                         b'{"messages":[' + b' ' * 70000 + b'{"from_id":"fixture"}]}',
                         b'{"type":"session_meta","payload":{"id":"fixture"}}',
                         b'{"type":"response_item","payload":{"role":"user"}}',
                         b'{"type":"user","message":{"role":"user","content":"fixture"}}',
                         b'[{"role":"user","content":"fixture"}]',
                         b'TELEGRAM_BOT_TOKEN=' + b'1' * 10 + b':' + b'Z' * 35,
                         b'TELEGRAM_API_HASH=' + b'a' * 32,
                         b'TELEGRAM_SESSION_STRING=' + b'Z' * 350,
                         b'<div class="page_wrap"><div class="message default"></div></div>'):
                path = Path(repo, "fixture")
                path.write_bytes(data)
                git("add", "fixture")
                path.write_bytes(b"safe")
                verify(True)
            git("add", "fixture")
            verify(False)

    def test_outgoing_history(self):
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                return subprocess.check_output(["git", *args], cwd=repo, env=ENV).strip()

            def verify(base, tip, block):
                result = subprocess.run([sys.executable, GUARD, "--range", base, tip],
                                        cwd=repo, env=ENV, capture_output=True)
                self.assertEqual(result.returncode, int(block), result.stderr)
                if block:
                    self.assertIn(b"Blocked", result.stderr)
                    self.assertNotIn(b"fixture", result.stderr)

            git("init", "-q")
            git("config", "user.name", "Test")
            git("config", "user.email", "test@example.invalid")
            git("config", "commit.gpgsign", "false")
            Path(repo, "safe").write_bytes(b"fixture")
            git("add", "safe")
            git("commit", "-qm", "base")
            base = git("rev-parse", "HEAD")
            retired = Path(repo, "retired")
            retired.write_bytes(git("rev-parse", "HEAD:safe") + b"\n")
            result = subprocess.run([sys.executable, GUARD, "--blocked-blobs", retired],
                                    cwd=repo, env=ENV, capture_output=True)
            self.assertIn(b"previously removed", result.stderr)
            git("mv", "safe", ".env")
            git("commit", "-qm", "intermediate")
            git("mv", ".env", "safe")
            git("commit", "-qm", "clean tip")
            clean = git("rev-parse", "HEAD")
            verify(base, clean, True)

            # A new branch has an all-zero "before". Its clean tip must not
            # hide an intermediate commit that added a local file.
            git("update-ref", "refs/remotes/origin/main", base)
            workflow = (GUARD.parent.parent / ".github/workflows/ci.yml").read_text()
            step = workflow.split("name: Check public files", 1)[1].split("run: |", 1)[1]
            script = textwrap.dedent(step.split("python3 ops/test-public-files.py", 1)[0])
            script = script.replace("ops/check-public-files.py", '"$GUARD"')
            def run_step(before, tip):
                return subprocess.run(["bash", "-ec", script], cwd=repo, capture_output=True,
                                      env={**ENV, "BEFORE": before, "GITHUB_SHA": tip.decode(),
                                           "GUARD": str(GUARD)})

            zero_before = "0" * len(base)
            self.assertEqual(run_step(zero_before, base).returncode, 0)
            for before in (zero_before, "f" * len(base), base.decode()):
                result = run_step(before, clean)
                self.assertIn(b"Blocked a local path", result.stderr)
                self.assertNotEqual(result.returncode, 0)

            def push(tip, previous, blocked=None):
                args = [sys.executable, GUARD, "--pre-push", "origin"]
                if blocked:
                    args.extend(["--blocked-history", blocked])
                return subprocess.run(args, cwd=repo, env=ENV, capture_output=True,
                                      input=b"HEAD " + tip + b" refs/heads/dev " + previous + b"\n")

            zero = b"0" * len(base)
            self.assertIn(b"Blocked a local path", push(clean, base).stderr)
            self.assertIn(b"Blocked a local path", push(clean, zero).stderr)
            self.assertEqual(push(zero, clean).returncode, 0)
            blocked = Path(repo, "blocked")
            blocked.write_bytes(base + b"\n")
            self.assertIn(b"Blocked obsolete", push(clean, clean, blocked).stderr)
            git("tag", "-a", "fixture", "-m", "1" * 10 + ":" + "Z" * 35)
            self.assertIn(b"Blocked sensitive tag", push(git("rev-parse", "fixture"), clean).stderr)
            git("commit", "--allow-empty", "-qm", "safe")
            safe_tip = git("rev-parse", "HEAD")
            verify(clean, safe_tip, False)
            self.assertEqual(run_step(clean.decode(), safe_tip).returncode, 0)
            git("commit", "--allow-empty", "-qm", "fixture " + "1" * 10 + ":" + "Z" * 35)
            verify(clean, git("rev-parse", "HEAD"), True)


if __name__ == "__main__":
    unittest.main()
