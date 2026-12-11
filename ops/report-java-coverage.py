"""Show actual JaCoCo counts in the job log without changing the Maven gates."""
from pathlib import Path
from xml.etree import ElementTree

report = ElementTree.parse(Path("target/site/jacoco/jacoco.xml")).getroot()
for counter in report.findall("counter"):
    if counter.get("type") in ("BRANCH", "LINE"):
        covered, missed = int(counter.get("covered")), int(counter.get("missed"))
        print(f"JaCoCo {counter.get('type')} {covered}/{covered+missed} = {covered/(covered+missed):.4%}")

gaps = []
for package in report.findall("package"):
    for source in package.findall("sourcefile"):
        branches = [(int(line.get("nr")), int(line.get("mb"))) for line in source.findall("line")
                    if int(line.get("mb"))]
        lines = [line.get("nr") for line in source.findall("line") if not int(line.get("ci"))]
        if branches or lines:
            gaps.append((sum(count for _, count in branches), len(lines), source.get("name"),
                         ",".join(f"{line}x{count}" for line, count in branches), ",".join(lines)))
for missed, count, name, branches, lines in sorted(gaps, reverse=True):
    print(f"JaCoCo gaps {name} B{missed} L{count} branches={branches} lines={lines}")
