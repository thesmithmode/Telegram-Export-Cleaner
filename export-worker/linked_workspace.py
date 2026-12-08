"""Private, crash-recoverable temporary workspaces for link-preserving exports."""

from contextlib import ExitStack, contextmanager
from contextvars import ContextVar
import fcntl
import os
from pathlib import Path
import re
import shutil
import stat
import tempfile
import uuid


_CURRENT_WORKSPACE: ContextVar[str | None] = ContextVar("linked_export_workspace", default=None)
_JOB_NAME_RE = re.compile(r"^job-[0-9a-f]{32}$")


def current_linked_workspace() -> str | None:
    return _CURRENT_WORKSPACE.get()


def _check_owned_directory(path: Path) -> None:
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
        raise OSError(f"Unsafe linked-export workspace root: {path}")


@contextmanager
def _owned_lock(path: Path, flags: int = os.O_CREAT):
    fd = os.open(path, flags | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid():
            raise OSError("Unowned or invalid linked-export lock")
        yield fd
    finally:
        os.close(fd)


def _sweep_locked(root: Path) -> None:
    for entry in root.iterdir():
        if not _JOB_NAME_RE.fullmatch(entry.name):
            continue
        try:
            info = entry.lstat()
            if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
                continue
            with _owned_lock(entry / ".lock") as lock_fd:
                try:
                    fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    continue
                shutil.rmtree(entry)
        except FileNotFoundError:
            continue


@contextmanager
def linked_export_workspace(base_dir: str | None = None):
    """Yield a private job directory and reclaim only unlocked stale job dirs."""
    base = Path(base_dir or tempfile.gettempdir()).resolve()
    base.mkdir(parents=True, exist_ok=True)
    root = base / f".telegram-link-exports-{os.getuid()}"
    try:
        root.mkdir(mode=0o700)
    except FileExistsError:
        pass
    _check_owned_directory(root)
    os.chmod(root, 0o700)

    with _owned_lock(root / ".registry.lock") as registry_fd, ExitStack() as job_lock:
        fcntl.flock(registry_fd, fcntl.LOCK_EX)
        try:
            _sweep_locked(root)
            job_dir = root / f"job-{uuid.uuid4().hex}"
            job_dir.mkdir(mode=0o700)
            try:
                job_fd = job_lock.enter_context(_owned_lock(job_dir / ".lock", os.O_CREAT | os.O_EXCL))
                fcntl.flock(job_fd, fcntl.LOCK_EX)
            except BaseException:
                shutil.rmtree(job_dir, ignore_errors=True)
                raise
        finally:
            fcntl.flock(registry_fd, fcntl.LOCK_UN)

        token = _CURRENT_WORKSPACE.set(str(job_dir))
        try:
            yield str(job_dir)
        finally:
            _CURRENT_WORKSPACE.reset(token)
            fcntl.flock(registry_fd, fcntl.LOCK_EX)
            shutil.rmtree(job_dir, ignore_errors=True)
