"""Require the exact migration scenarios, including pytest's non-JUnit outcomes."""
import json
import os
from pathlib import Path
from collections import defaultdict


def cases(module, name, params=""):
    node = f"tests/test_{module}.py::{name}"
    return {f"{node}[{value}]" for value in params.split()} if params else {node}


def migration(name, params=""):
    return cases("cache_migration", "test_" + name, params)


UNIT = (
    migration("cutover_preserves_every_row_and_repeat_skips")
    | migration("candidate_drift_blocks_replace", "messages visible coverage dates meta artifacts version index short")
    | migration("crash_reentry_never_discards_worker_writes", "preparing ready installed verified armed")
    | migration("before_start_failure_restores_verified_source")
    | migration("refuse_ambiguous_source", "missing journal empty wrong link unknown broken")
    | migration("first_install_does_not_create_database")
    | migration("unavailable_source_cannot_switch", "disk writer reader time lock sync")
    | migration("wal_commit_is_not_lost")
    | migration("bad_journal_refuses_even_incremental")
    | migration("failed_io_and_uncertain_reentry", "replace restore checkpoint late backup unknown_phase")
    | migration("migrated_history_expands_in_both_directions")
    | migration("late_change_blocks_cutover_and_rollback_certificate")
    | migration("confirm_previous_requires_exact_unstarted_operation")
    | migration("real_row_limit_after_switch")
    | migration("no_savings_on_bloated_source_blocks_switch")
    | migration("offline_command_requires_host_approval", "approved denied")
    | migration("header_estimate_never_authorizes_change")
    | cases("message_cache", "TestEviction::test_idle_vacuum_drains_free_pages_in_bounded_batches")
    | cases("message_cache", "TestEviction::test_idle_vacuum_does_not_convert_legacy_database")
    | cases("message_cache", "TestEviction::test_row_cap_trims_old_rows_and_clips_coverage")
    | cases("date_coverage_regression", "test_cancelled_batch_is_durable_but_never_marks_date_covered")
    | cases("date_coverage_regression", "test_partial_day_batch_does_not_hide_wider_date_request")
    | cases("date_coverage_regression", "test_last_24h_then_3d_fetches_the_previous_days_missing_morning")
    | cases("scheduled_delivery_journal", "test_delivery_resume_uses_persistent_journal")
    | cases("scheduled_ack_backoff", "test_background_retry_cannot_double_count_inflight_first_ack")
)
E2E = cases("export_acceptance", "test_new_manual_export_after_mid_history_cancel_fills_gap_and_sends_once",
            "restart migration") | cases("export_acceptance", "test_fresh_worker_resumes_same_interrupted_manual_export",
                                        "restart migration")
EXPECTED = {"unit": UNIT, "e2e": E2E}
REPORTS = defaultdict(list)
PASSED = [[phase, "passed"] for phase in ("setup", "call", "teardown")]


def complete(required, report):
    return (bool(required) and isinstance(report, dict) and set(report) == required
            and all(value == PASSED for value in report.values()))


def pytest_runtest_logreport(report):
    if report.nodeid in EXPECTED[os.environ["CACHE_TEST_GROUP"]]:
        outcome = "xfail/xpass" if hasattr(report, "wasxfail") else report.outcome
        REPORTS[report.nodeid].append([report.when, outcome])


def pytest_sessionfinish(session, exitstatus):
    group = os.environ["CACHE_TEST_GROUP"]
    path = Path(os.environ["RUNNER_TEMP"]) / f"cache-{group}.json"
    with path.open("x") as stream:
        json.dump(REPORTS, stream, sort_keys=True)
    required = EXPECTED[group]
    if not complete(required, json.loads(path.read_text())):
        print("Missing or incomplete cache tests:", sorted(n for n in required if REPORTS.get(n) != PASSED))
        session.exitstatus = 1
