"""Offline publication guard regression tests, with synthetic fixtures only."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

GUARD = Path(__file__).with_name("check-public-files.py")


class PublicFilesTest(unittest.TestCase):
    def test_index(self):
        with tempfile.TemporaryDirectory() as repo:
            def git(*args):
                subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True)

            def verify(block):
                result = subprocess.run([sys.executable, GUARD], cwd=repo, capture_output=True)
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
            for name in (".codex/hooks.json", "nested/.claude/data", ".serena/x",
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
                         b'<div class="page_wrap"><div class="message default"></div></div>'):
                path = Path(repo, "fixture")
                path.write_bytes(data)
                git("add", "fixture")
                path.write_bytes(b"safe")
                verify(True)
            git("add", "fixture")
            verify(False)


if __name__ == "__main__":
    unittest.main()
