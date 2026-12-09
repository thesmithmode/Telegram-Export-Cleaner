"""User-facing worker text. Missing translations fail CI, not silently mid-message."""

import json
from pathlib import Path

CATALOG = json.loads(Path(__file__).with_name("worker_messages.json").read_text(encoding="utf-8"))


def msg(language: str | None, key: str, *args) -> str:
    # Old Redis records predate the language field; preserve their worker default.
    return CATALOG[language if language in CATALOG else "ru"][key].format(*args)
