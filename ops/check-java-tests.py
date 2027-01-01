"""Fail CI when a required Java suite did not actually run."""

from pathlib import Path
import argparse
import os
import sys
import xml.etree.ElementTree as ET


ZAI_OVERLOAD_ABORT = "Z.ai overload (HTTP 429, code 1305) persisted after retries"

REDIS_SUITES = {
    "com.tcleaner.bot.ExportJobProducerRedisIntegrationTest": 9,
    "com.tcleaner.ai.AiValidationAdmissionRedisIntegrationTest": 3,
    "com.tcleaner.api.IdempotencyKeyFilterIntegrationTest": 6,
}
MIGRATION_SUITES = {
    "com.tcleaner.dashboard.migration.LiquibaseDriftGateTest": 2,
    "com.tcleaner.dashboard.migration.RecapRedeployTest": 6,
}


TRANSLATION_SUITES = {"com.tcleaner.bot.BotTranslationCompletenessTest": 21}


def is_zai_overload(skip: ET.Element) -> bool:
    if "message" in skip.attrib:
        return skip.get("message") == ZAI_OVERLOAD_ABORT
    # Surefire can serialize an aborted test as a stack trace in CDATA.
    # Match the exception itself, never a nested cause or a substring.
    aborted = "org.opentest4j.TestAbortedException"
    first_line = (skip.text or "").partition("\n")[0].rstrip("\r")
    return skip.get("type") == aborted and first_line == f"{aborted}: {ZAI_OVERLOAD_ABORT}"


def check_worker_pause(root, suite):
    if suite == "com.tcleaner.bot.ExportJobProducerRedisIntegrationTest":
        name = "acceptsInteractiveAndScheduledJobsWithoutRunningWorker"
        matches = root.findall(f"testcase[@name='{name}']")
        if len(matches) != 1 or any(matches[0].find(k) is not None for k in ("skipped", "failure", "error")):
            raise ValueError(f"missing or failed {name}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    required_suites = {
        "redis": REDIS_SUITES,
        "migration": MIGRATION_SUITES,
        "translations": TRANSLATION_SUITES,
        "ZaiLiveSmokeTest": {"com.tcleaner.ai.ZaiLiveSmokeTest": 1},
    }
    parser.add_argument("group", choices=required_suites)
    group = parser.parse_args().group
    suites = required_suites[group]
    reports = Path("target/surefire-reports")
    failed = False
    for suite, minimum in suites.items():
        report = reports / f"TEST-{suite}.xml"
        try:
            root = ET.parse(report).getroot()
            if root.tag != "testsuite" or root.attrib.get("name") != suite:
                raise ValueError("unexpected suite in report")
            check_worker_pause(root, suite)
            tests, skipped, failures, errors = (
                int(root.attrib[field]) for field in ("tests", "skipped", "failures", "errors")
            )
            skipped_tests = root.findall("testcase/skipped")
            if (
                group == "ZaiLiveSmokeTest"
                and os.environ.get("GITHUB_REF") == "refs/heads/dev"
                and (tests, skipped, failures, errors) == (1, 1, 0, 0)
                and len(skipped_tests) == 1
                and is_zai_overload(skipped_tests[0])
            ):
                print(f"::warning::{suite}: {ZAI_OVERLOAD_ABORT}")
                continue
            if tests < minimum or skipped or failures or errors:
                raise ValueError(
                    f"expected at least {minimum} tests and no skips or failures; "
                    f"got {tests} tests, {skipped} skipped, {failures} failures, {errors} errors"
                )
        except (OSError, ET.ParseError, KeyError, ValueError) as exc:
            print(f"{suite}: {exc}", file=sys.stderr)
            failed = True
        else:
            print(f"{suite}: {tests} tests passed (0 skipped)")
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
