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
    | migration("keep_legacy_checks_without_replacing_or_rebuilding")
    | migration("keep_legacy_rollback_rechecks_source")
    | migration("keep_legacy_after_completed_rollback")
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
    | migration("reclaim_interrupted_copies_before_rechecking_space", "ready released")
    | migration("worker_content_version_compatibility", "3 4")
    | migration("growth_after_preflight_allows_verified_rollback")
    | migration("interrupted_first_journal_write_recovers_only_empty_workdir")
    | migration("interrupted_installed_comparison_can_resume")
    | migration("preflight_rejects_unsupported_format_before_drain")
    | migration("damaged_backup_during_approval_blocks_replace")
    | migration("repeated_denials_do_not_accumulate_staging_copies")
    | migration("header_estimate_never_authorizes_change")
    | migration("preflight_accounts_for_uncheckpointed_growth")
    | cases("cache_schema_compatibility", "test_unknown_table_schema_refused",
            "check-0 check-2 collate-0 collate-2 strict-0 strict-2")
    | cases("cache_schema_compatibility", "test_known_schema_and_legacy_alters",
            " ".join(f"initial{i}-{mode}" for i in range(8) for mode in (0, 2)))
    | cases("scheduled_export_integration", "test_busy_file_only_multifile_message", "2 11")
    | cases("cold_cache_completeness", "test_cold_fetch_persists_partial_rows_and_retry_recovers_them")
    | cases("cold_cache_completeness", "test_cold_id_fetch_does_not_skip_conversion_failure_or_mark_gap_checked")
    | cases("id_cache_timeout", "test_id_cache_history_timeout_persists_batch_but_never_returns_partial_export",
            "new gap old")
    | cases("account_router", "test_spooled_export_after_flood_keeps_first_batch_and_does_not_repeat_count")
    | cases("batch_loop", "test_run_batch_loop_cancel_during_flush_returns_none")
    | cases("batch_loop", "test_run_batch_loop_export_cancelled_flushes_partial_and_raises")
    | cases("batch_loop", "test_run_batch_loop_full_batch_triggers_intermediate_flush")
    | cases("export_worker", "test_id_cache_partial_and_cancellation_branches")
    | cases("export_worker", "test_fallback_cache_batch_cancel_and_tracker_finalize_error_cleanup")
    | cases("cache_stats", "test_dashboard_never_counts_provisional_cache_rows", "0 1")
    | cases("cache_stats", "TestBuildSnapshotTotals::test_totals_sum_from_chat_meta")
    | cases("message_cache", "TestMissingRanges::test_checked_empty_gap_is_not_reported_again")
    | cases("message_cache", "TestMissingRanges::test_checked_sparse_gap_keeps_visible_ranges_separate")
    | cases("message_cache", "TestStoreMessagesAtomicity::test_rollback_leaves_previously_stored_data_intact")
    | cases("message_cache", "TestExportLines::test_reopening_keeps_canonical_rows_but_retires_old_format_artifact")
    | cases("message_cache", "TestExportArtifacts::test_mismatched_artifact_remains_available_as_incremental_base")
    | cases("message_cache", "TestEviction::test_policy_evicts_expired_topics_and_trims_oversized_topics")
    | cases("message_cache", "TestEviction::test_byte_pressure_uses_lru_after_row_cap_trimming")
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
