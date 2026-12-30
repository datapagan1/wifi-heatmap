"""Reject empty runs and missing suites, then summarize counts and JaCoCo lines."""

import json
import os
import xml.etree.ElementTree as ET
from pathlib import Path

build = Path("app/build")
reports = build / "test-results"
suites = set()
total = 0
for report in (reports / "testDebugUnitTest").glob("TEST-*.xml"):
    root = ET.parse(report).getroot()
    if any(int(root.attrib[key]) for key in ("errors", "failures", "skipped")):
        raise SystemExit(f"Failed or skipped tests in {report}")
    if len(root.findall("testcase")):
        suites.add(root.attrib["name"].split(".")[-1])
        total += len(root.findall("testcase"))

expected = {"VisualTest", "InterfaceTest", "ExportTest", "SurveyTest", "SimulationTest", "PingTest"}
if expected - suites:
    raise SystemExit(f"Missing test suites: {sorted(expected - suites)}")

images = {p.name for p in Path("app/src/test/screenshots").glob("*.png")}
verified = set()
for result in (reports / "roborazzi/results").glob("*.json"):
    capture = json.loads(result.read_text())
    if capture["type"] == "unchanged":
        verified.add(Path(capture["golden_file_path"]).name)
if not images or images != verified:
    raise SystemExit(f"Unverified screenshots: {images ^ verified}")

coverage = ET.parse(build / "reports/coverage/test/debug/report.xml")
line = coverage.find('./counter[@type="LINE"]')
covered, missed = int(line.attrib["covered"]), int(line.attrib["missed"])
summary = f"{total} tests passed, including {len(images)} visual checks. JaCoCo line coverage {covered / (covered + missed):.1%}."
print(summary)
if "GITHUB_STEP_SUMMARY" in os.environ:
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as out:
        print(summary, file=out)
