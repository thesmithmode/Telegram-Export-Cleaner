#!/usr/bin/env python3
"""Copy an old financial snapshot and add empty tables introduced later."""
import argparse
import os
import sqlite3
from pathlib import Path


def normalize(source: Path, destination: Path) -> None:
    source = source.resolve(strict=True)
    destination = destination.absolute()
    fd = os.open(destination, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    os.close(fd)
    try:
        with sqlite3.connect(source.as_uri() + '?mode=ro', uri=True) as original:
            with sqlite3.connect(destination) as copy:
                original.backup(copy)
                copy.execute('CREATE TABLE IF NOT EXISTS recap_compensation_incidents '
                             '(id TEXT, starts INTEGER, ends INTEGER, actor TEXT, created INTEGER)')
                copy.execute('CREATE TABLE IF NOT EXISTS recap_compensation_awards '
                             '(incident_id TEXT, owner INTEGER, grant_id TEXT, amount INTEGER, created INTEGER)')
    except BaseException:
        destination.unlink(missing_ok=True)
        raise


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('destination', type=Path)
    args = parser.parse_args()
    normalize(args.source, args.destination)
