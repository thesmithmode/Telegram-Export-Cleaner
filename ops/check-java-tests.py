"""Fail CI when a required Java suite did not actually run."""

from pathlib import Path
import argparse
import sys
import xml.etree.ElementTree as ET


REDIS_SUITES = {
    "com.tcleaner.bot.ExportJobProducerRedisIntegrationTest": 9,
    "com.tcleaner.ai.AiValidationAdmissionRedisIntegrationTest": 3,
    "com.tcleaner.api.IdempotencyKeyFilterIntegrationTest": 6,
}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("group", choices=("redis", "ZaiLiveSmokeTest", "OpenRouterLiveSmokeTest"))
    group = parser.parse_args().group
    suites = REDIS_SUITES if group == "redis" else {f"com.tcleaner.ai.{group}": 1}
    reports = Path("target/surefire-reports")
    failed = False
    for suite, minimum in suites.items():
        report = reports / f"TEST-{suite}.xml"
        try:
            root = ET.parse(report).getroot()
            if root.tag != "testsuite" or root.attrib.get("name") != suite:
                raise ValueError("unexpected suite in report")
            tests, skipped, failures, errors = (
                int(root.attrib[field]) for field in ("tests", "skipped", "failures", "errors")
            )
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
