"""Exercise the Redis gate against this build's actual Surefire reports."""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET


CHECK = Path(__file__).resolve().with_name("check-java-tests.py")
REPORTS = Path("target/surefire-reports")


class RedisReportsTest(unittest.TestCase):
    def test_each_idempotency_case_is_required_even_when_counts_stay_the_same(self):
        with tempfile.TemporaryDirectory() as tmp:
            reports = Path(tmp) / REPORTS
            reports.mkdir(parents=True)
            for source in REPORTS.glob("TEST-*.xml"):
                shutil.copyfile(source, reports / source.name)
            check = [sys.executable, CHECK, "redis"]
            good = subprocess.run(check, cwd=tmp, capture_output=True, text=True)
            self.assertEqual(good.returncode, 0, good.stderr)
            for suffix, names in (
                ("", ("firstRequestPasses", "definitiveBadRequestReleasesTheReservationForACorrectedRequest",
                      "duplicateRequestReturns409", "setIfAbsentIsAtomic", "invalidKeyDoesNotReserveRedisEntry",
                      "successfulRequestReservesKeyForOneDay")),
                ("Uri", ("sameKeyDifferentUrisAreIndependent",)),
                ("Unavailable", ("failClosedReturns503WhenRedisDown",)),
            ):
                report = f"TEST-com.tcleaner.api.IdempotencyKeyFilter{suffix}IntegrationTest.xml"
                for name in names:
                    with self.subTest(name=name):
                        tree = ET.parse(REPORTS / report)
                        tree.find(f"testcase[@name='{name}']").set("name", "unrelatedScenario")
                        tree.write(reports / report, encoding="utf-8")
                        bad = subprocess.run(check, cwd=tmp, capture_output=True, text=True)
                        self.assertEqual(bad.returncode, 1, bad.stdout)
                        self.assertIn(name, bad.stderr)
                shutil.copyfile(REPORTS / report, reports / report)


if __name__ == "__main__":
    unittest.main()
