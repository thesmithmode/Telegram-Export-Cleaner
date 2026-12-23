"""Inspect Git objects, never the unstaged contents of the working directory."""
import argparse
import fnmatch
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

LOCAL_DIRS = {
    "memories", "rollout_summaries",
    ".codex", ".claude", ".memory", ".agents", ".agent", ".serena", ".qwen",
    ".gemini", ".cursor", ".windsurf", ".opencode", ".aws", ".ssh", ".idea",
    ".vscode", ".planning", ".kilo", ".kilocode", ".continue", ".roo",
    ".agent-memory", ".autoresearch", ".kilofiles", "agent-memory", "autoresearch", "chat_export", "backups",
}
LOCAL_FILES = (
    ".envrc", ".envrc.*",
    "claude.md", "qwen.md", "gemini.md", "memory.md", "agents.local.md",
    ".mcp.json", "opencode.json", ".cursorrules", ".env", ".env.*", "*.env",
    "*.log", "*.log.*", "*.session*", "*.db", "*.db-*", "*.db.*", "*.sqlite*", "*.pem",
    "*.key", "*.p12", "*.pfx", "*.bundle", "*.zip", "*.tar", "*.tar.*", "*.gz",
    "credentials.json", "secrets.json", "id_rsa", "id_ed25519", "result.json",
    ".npmrc", ".netrc", ".git-credentials", ".pypirc", ".claude.json", ".claude.json.*",
    ".coverage", ".coverage.*", "agents.md", "memory_summary.md", "*.jsonl", "*.receipt-*", "*.7z", "*.rar",
    "messages*.html", "tcleaner_output.txt",
)


def local_path(path):
    name = path.casefold()
    if path in (".env.example", "AGENTS.md"):
        return False
    parts = PurePosixPath(name).parts
    return (any(part in LOCAL_DIRS or part.startswith(
                ("контекст", "development_context", "chatexport", "chat_export", "chatsexport"))
                for part in parts)
            or name.startswith(("cache/", "dashboard/", "docs/superpowers/", "export-worker/research/",
                                "export-worker/session/", "design/uploads/"))
            or any(fnmatch.fnmatchcase(parts[-1], rule) for rule in LOCAL_FILES))


CREDENTIAL = re.compile(
    rb"(?<![0-9])[0-9]{7,12}:[a-zA-Z0-9_-]{35}"
    rb"|(?:telegram_)?api_hash[\"']?\s*[:=]\s*[\"']?[0-9a-f]{32}"
    rb"|(?:telegram_)?session_string[\"']?\s*[:=]\s*[\"']?[a-z0-9_=-]{100,}",
    re.I,
)


def private_data(data):
    data = data.removeprefix(b"\xef\xbb\xbf").lstrip()
    if data.startswith((b"SQLite format 3\0", b"PK\x03\x04", b"# v2 git bundle", b"# v3 git bundle")):
        return True
    if CREDENTIAL.search(data):
        return True
    if data.startswith((b"{", b"[")):
        return ((re.search(rb'"messages"\s*:\s*\[', data)
                 and re.search(rb'"(?:from_id|actor_id|date_unixtime)"\s*:', data))
                or (re.search(rb'"type"\s*:\s*"(?:session_meta|response_item|event_msg)"', data)
                    and b'"payload"' in data)
                or (re.search(rb'"role"\s*:\s*"(?:user|assistant)"', data)
                    and b'"content"' in data))
    return data.startswith(b"<") and b'class="page_wrap"' in data and b'class="message ' in data


def git(*args):
    return subprocess.check_output(["git", "--no-replace-objects", *args])


def unsafe_example(data):
    # These fields must stay empty or use the documented example values.
    examples = {
        b"TELEGRAM_API_ID": b"YOUR_API_ID_HERE", b"TELEGRAM_API_HASH": b"YOUR_API_HASH_HERE",
        b"TELEGRAM_PHONE_NUMBER": b"+0000000000", b"TELEGRAM_BOT_TOKEN": b"your-bot-token-here",
        b"DASHBOARD_ADMIN_TG_ID": b"0", b"TELEGRAM_SESSION_STRING": b"",
        b"TELEGRAM_FALLBACK_API_ID": b"", b"TELEGRAM_FALLBACK_API_HASH": b"",
        b"TELEGRAM_FALLBACK_SESSION_STRING": b"",
    }
    for line in data.removeprefix(b"\xef\xbb\xbf").splitlines():
        match = re.match(rb"\s*(?:export\s+)?['\"]?(\w+)['\"]?\s*=(.*)", line)
        if not match:
            continue
        key, value = match[1].upper(), match[2].strip()
        sensitive = re.search(rb"(?:^|_)(?:API_KEY|MASTER_KEY|SSH_KEY|PRIVATE_KEY|TOKEN|PASSWORD|SECRET)$", key)
        if (key in examples or sensitive) and value and value != examples.get(key):
            return True
    return False


def index_entries():
    for entry in git("ls-files", "-s", "-z").split(b"\0"):
        if entry:
            fields, raw = entry.split(b"\t", 1)
            yield raw, fields.split()[1]


def outgoing_entries(revisions):
    # Compare merges to every parent. A rename to a private path must count as
    # an addition even when its blob already exists in the public history.
    records = iter(git("log", "--format=", "--raw", "--root", "--no-abbrev", "-m",
                       "--no-renames", "-z", *revisions, "--").split(b"\0"))
    for entry in records:
        if entry:
            _, _, _, oid, status = entry.split()
            path = next(records)
            if status != b"D":
                yield path, oid


def check(entries, blocked_blobs):
    seen = set()
    with subprocess.Popen(["git", "--no-replace-objects", "cat-file", "--batch"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as blobs:
        for raw, oid in entries:
            if oid in blocked_blobs or local_path(os.fsdecode(raw)):
                sys.exit("Blocked a local path or previously removed file. Review the changes privately.")
            if oid in seen and raw != b".env.example":
                continue
            seen.add(oid)
            blobs.stdin.write(oid + b"\n")
            blobs.stdin.flush()
            _, kind, size = blobs.stdout.readline().split()
            # Bound memory and fail closed for opaque/oversized inputs.
            if kind != b"blob" or int(size) > 8 * 1024 * 1024:
                sys.exit("Blocked a non-file or a file larger than 8 MiB.")
            data = blobs.stdout.read(int(size))
            if len(data) != int(size) or blobs.stdout.read(1) != b"\n":
                raise EOFError("Incomplete Git blob")
            if private_data(data) or (raw == b".env.example" and unsafe_example(data)):
                sys.exit("Blocked sensitive file content. Review the changes privately.")
        blobs.stdin.close()
        if blobs.wait():
            raise RuntimeError("Cannot read Git objects")


def commit(oid):
    if not re.fullmatch(r"[0-9a-f]{40}|[0-9a-f]{64}", oid):
        sys.exit("Expected a full Git object ID.")
    return git("rev-parse", "--verify", oid + "^{commit}").strip().decode()


def check_range(revisions, blocked_blobs):
    for message in git("log", "-z", "--format=%B", *revisions, "--").split(b"\0"):
        if private_data(message):
            sys.exit("Blocked sensitive commit metadata.")
    check(outgoing_entries(revisions), blocked_blobs)


def pre_push(remote, blocked_history, blocked_blobs):
    os.environ["GIT_NO_REPLACE_OBJECTS"] = "1"
    updates = []
    for line in sys.stdin:
        _, tip, _, base = line.split()
        if not tip.strip("0"):  # deletion
            continue
        head = commit(tip)
        while head != tip:
            tag = git("cat-file", "tag", tip)
            if private_data(tag):
                sys.exit("Blocked sensitive tag metadata.")
            tip = tag.splitlines()[0].split()[1].decode()
        revisions = [head]
        if base.strip("0"):
            revisions.append("^" + commit(base))
        elif remote == "origin":
            # New branch or tag. Only trust existing public branch baselines.
            revisions.extend("^" + sha for sha in git(
                "for-each-ref", "--format=%(objectname)", "refs/remotes/origin/dev",
                "refs/remotes/origin/main").decode().split())
        updates.append(revisions)
    if not updates:
        return
    if blocked_history:
        old = set(blocked_history.read_bytes().splitlines())
        if not old or old.intersection(git("rev-list", *(u[0] for u in updates)).splitlines()):
            sys.exit("Blocked obsolete history. Start from the cleaned remote branch.")
    for revisions in updates:
        check_range(revisions, blocked_blobs)
        subprocess.run(["gitleaks", "git", "--redact=100", "--no-banner",
                        "--log-opts=-m " + " ".join(revisions)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--range", nargs=2, metavar=("BASE", "TIP"))
    mode.add_argument("--pre-push", metavar="REMOTE")
    parser.add_argument("--blocked-history", type=Path)
    parser.add_argument("--blocked-blobs", type=Path)
    args = parser.parse_args()
    blocked = set()
    if args.blocked_blobs:
        blocked.update(args.blocked_blobs.read_bytes().splitlines())
        if not blocked:
            sys.exit("Empty list of blocked files.")
    if args.pre_push:
        pre_push(args.pre_push, args.blocked_history, blocked)
    elif args.range:
        base, tip = args.range
        check_range([commit(tip), "^" + commit(base)], blocked)
    else:
        check(index_entries(), blocked)
