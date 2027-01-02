"""Scoped configuration for real worker clients and their storage."""
from contextlib import contextmanager

from config import settings


@contextmanager
def worker_settings(**values):
    unknown = values.keys() - type(settings).model_fields.keys()
    if unknown:
        raise ValueError(f"Unknown worker settings: {sorted(unknown)}")
    original = {key: getattr(settings, key) for key in values}
    try:
        for key, value in values.items():
            setattr(settings, key, value)
        yield settings
    finally:
        for key, value in original.items():
            setattr(settings, key, value)
