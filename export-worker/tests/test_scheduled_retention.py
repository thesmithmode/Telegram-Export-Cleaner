import sqlite3
import time

import pytest

from delivery_journal import DeliveryJournal, ScheduledDeliveryJournal


@pytest.fixture
def journals(tmp_path):
    return ScheduledDeliveryJournal(tmp_path / "parts.db"), DeliveryJournal(tmp_path / "acks.db")


def part(journal, key, confirmed=True):
    journal._claim(key)
    if confirmed:
        journal._confirm(key, [123])


def age(journal):
    with sqlite3.connect(journal.path) as db:
        db.execute("UPDATE scheduled_completions SET completed_at=0, next_check=0")


def test_retention_gates_and_exact_prefix(journals):
    parts, ack = journals
    for task in ("a_b", "axb", "ack", "final", "unknown", "fresh"):
        part(parts, task + ":files:0", task != "unknown")
        parts.completed(task, 42, 7)
    assert parts.due_for_retirement(ack) == []
    age(parts)
    ack.store_scheduled_ack("ack", 42, "d")
    ack.defer_scheduled_ack("ack", 42, "d")
    ack.store("final", {})
    assert {r["taskId"] for r in parts.due_for_retirement(ack)} == {"a_b", "axb", "fresh"}
    assert parts.due_for_retirement(ack) == []
    parts.retire(["a_b"])
    assert parts.message_ids("a_b:files:0") is None
    assert parts.message_ids("axb:files:0") == [123]


def test_cancelled_and_changes_are_never_retired(journals):
    parts, ack = journals
    part(parts, "with:files:0")
    parts.completed("with", 42, 7, cancelled=True)
    parts.completed("empty", 42, 7, cancelled=True)
    parts.completed("changed", 42, 7)
    part(parts, "changed:text:0", False)
    age(parts)
    assert {r["taskId"] for r in parts.due_for_retirement(ack)} == {"empty"}
    parts.retire(["empty", "changed", "with"])
    assert parts.message_ids("changed:text:0") is None
    with sqlite3.connect(parts.path) as db:
        assert db.execute("SELECT COUNT(*) FROM scheduled_delivery_parts").fetchone()[0] == 2


def test_limit_and_skipped_checks_are_delayed(journals):
    parts, ack = journals
    for i in range(102):
        parts.completed(f"run_{i}", 42, 7)
        ack.store_scheduled_ack(f"run_{i}", 42, "d")
    age(parts)
    assert parts.due_for_retirement(ack) == []
    with sqlite3.connect(parts.path) as db:
        assert db.execute("SELECT COUNT(*) FROM scheduled_completions WHERE next_check > ?", (time.time(),)).fetchone()[0] == 100
    assert parts.due_for_retirement(ack) == []


@pytest.mark.parametrize("task", ["bad:id", "%", "", "a/b"])
def test_invalid_task(journals, task):
    with pytest.raises(ValueError):
        journals[0].completed(task, 42, 7)
    with pytest.raises(ValueError):
        journals[0].retire([task])


def test_changed_confirmed_parts_are_preserved(journals):
    parts, ack = journals
    part(parts, "run:files:0")
    parts.completed("run", 42, 7)
    age(parts)
    assert len(parts.due_for_retirement(ack)) == 1
    part(parts, "run:text:0")
    parts.retire(["run"])
    assert parts.message_ids("run:files:0") == [123]
    assert parts.message_ids("run:text:0") == [123]
    with sqlite3.connect(parts.path) as db:
        assert db.execute("SELECT COUNT(*) FROM scheduled_completions WHERE task_id='run'").fetchone()[0] == 1
