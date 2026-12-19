"""Check the index so unstaged edits cannot hide a local file from the hook."""
import fnmatch
import os
from pathlib import PurePosixPath
import re
import subprocess
import sys

LOCAL_DIRS = {
    ".codex", ".claude", ".memory", ".agents", ".agent", ".serena", ".qwen",
    ".gemini", ".cursor", ".windsurf", ".opencode", ".aws", ".ssh", ".idea",
    ".vscode", ".planning", ".kilo", ".kilocode", ".continue", ".roo",
    ".agent-memory", ".autoresearch", ".kilofiles", "agent-memory", "autoresearch", "chat_export", "backups",
}
LOCAL_FILES = (
    "claude.md", "qwen.md", "gemini.md", "memory.md", "agents.local.md",
    ".mcp.json", "opencode.json", ".cursorrules", ".env", ".env.*", "*.env",
    "*.log", "*.log.*", "*.session*", "*.db", "*.db-*", "*.db.*", "*.sqlite*", "*.pem",
    "*.key", "*.p12", "*.pfx", "*.bundle", "*.zip", "*.tar", "*.tar.*", "*.gz",
    "credentials.json", "secrets.json", "id_rsa", "id_ed25519", "result.json",
    "messages*.html", "tcleaner_output.txt",
)


def local_path(path):
    name = path.casefold()
    if name == ".env.example":
        return False
    parts = PurePosixPath(name).parts
    return (any(part in LOCAL_DIRS or part.startswith(
                ("контекст", "development_context", "chatexport", "chat_export", "chatsexport"))
                for part in parts)
            or name.startswith(("docs/superpowers/", "export-worker/research/",
                                "export-worker/session/", "design/uploads/"))
            or any(fnmatch.fnmatchcase(parts[-1], rule) for rule in LOCAL_FILES))


def private_data(data):
    data = data.removeprefix(b"\xef\xbb\xbf").lstrip()
    return (data.startswith((b"SQLite format 3\0", b"PK\x03\x04"))
            or (data.startswith(b"{") and re.search(rb'"messages"\s*:\s*\[', data)
                and re.search(rb'"(?:from_id|actor_id|date_unixtime)"\s*:', data))
            or (data.startswith(b"<") and b'class="page_wrap"' in data and b'class="message ' in data))


def check():
    entries = subprocess.check_output(["git", "ls-files", "-s", "-z"]).split(b"\0")
    suspects = 0
    with subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE) as blobs:
        for entry in filter(None, entries):
            fields, raw = entry.split(b"\t", 1)
            path = os.fsdecode(raw)
            if local_path(path):
                suspects += 1
                continue
            if fields.startswith(b"160000 "):
                continue
            blobs.stdin.write(fields.split()[1] + b"\n")
            blobs.stdin.flush()
            _, kind, size = blobs.stdout.readline().split()
            if kind != b"blob":
                raise ValueError("Expected a Git blob")
            # Telegram Desktop identifies the format in the first few records.
            block = blobs.stdout.read(min(int(size), 65536))
            if private_data(block):
                suspects += 1
            remaining = int(size) - len(block) + 1
            while remaining:
                chunk = blobs.stdout.read(min(remaining, 65536))
                if not chunk:
                    raise EOFError("Incomplete Git blob")
                remaining -= len(chunk)
        blobs.stdin.close()
        if blobs.wait():
            raise RuntimeError("Cannot read staged files")
    if suspects:
        sys.exit(f"Blocked {suspects} local or sensitive file(s). Review the index privately.")


if __name__ == "__main__":
    check()
