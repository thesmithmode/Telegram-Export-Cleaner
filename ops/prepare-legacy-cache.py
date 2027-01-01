"""One-time preparation of the running worker's legacy SQLite volume."""
import os
import stat
from contextlib import ExitStack


def checked_fd(stack, name, directory=None):
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
    if directory is None:
        flags |= os.O_DIRECTORY
    try:
        fd = os.open(name, flags, dir_fd=directory)
    except PermissionError:
        info = os.stat(name, dir_fd=directory, follow_symlinks=False)
        print(f"{name}: uid={info.st_uid} gid={info.st_gid} mode={stat.S_IMODE(info.st_mode):04o}")
        raise
    stack.callback(os.close, fd)
    info = os.fstat(fd)
    mode = stat.S_IMODE(info.st_mode)
    print(f"{name}: uid={info.st_uid} gid={info.st_gid} mode={mode:04o}")
    if (info.st_uid, info.st_gid) != (999, 999):
        raise SystemExit("Unexpected cache owner")
    if directory is not None:
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise SystemExit("Expected a single-link regular file")
        if info.st_dev != os.fstat(directory).st_dev:
            raise SystemExit("Unexpected cache device")
    required = 0o700 if directory is None else 0o600
    if mode & ~0o077 != required:
        raise SystemExit("Refusing to add permissions or change special bits")
    return fd


def prepare():
    if (os.geteuid(), os.getegid()) != (999, 999):
        raise SystemExit("Run as the cache owner")
    with ExitStack() as stack:
        root = checked_fd(stack, "/data/cache")
        try:
            db = checked_fd(stack, "messages.db", root)
        except FileNotFoundError:
            return
        header = os.read(db, 100)
        if len(header) != 100 or header[:20] != b"SQLite format 3\0\x20\x00\x02\x02":
            raise SystemExit("Unexpected SQLite format")
        if any(header[52:56]):
            return
        files = [db]
        for suffix in ("-wal", "-shm"):
            try:
                files.append(checked_fd(stack, "messages.db" + suffix, root))
            except FileNotFoundError:
                continue
        # Validate the entire set before changing any mode. Never reopen by name.
        for fd in [root, *files]:
            if os.fstat(fd).st_mode & 0o077:
                os.fchmod(fd, 0o700 if fd == root else 0o600)


if __name__ == "__main__":
    prepare()
