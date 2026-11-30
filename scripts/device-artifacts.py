#!/usr/bin/env python3
"""Prepare/verify the exact APK pair, and validate raw Android instrumentation results."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET


APK_FILES = {
    "app-r1test.apk": "app/build/outputs/apk/r1test/app-r1test.apk",
    "app-r1test-androidTest.apk": "app/build/outputs/apk/androidTest/r1test/app-r1test-androidTest.apk",
}


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def prepare(repository, bundle):
    source = json.loads((repository / "build/ci-evidence/run.json").read_text(encoding="utf-8"))
    bundle.mkdir(parents=True, exist_ok=True)
    artifacts = {}
    for name, relative in APK_FILES.items():
        target = bundle / name
        shutil.copyfile(repository / relative, target)
        artifacts[name] = digest(target)
    mapping = repository / "app/build/outputs/mapping/r1test"
    if mapping.is_dir():
        shutil.copytree(mapping, bundle / "mapping/r1test", dirs_exist_ok=True)
    (bundle / "manifest.json").write_text(
        json.dumps({"schema": 1, "source": source, "artifacts": artifacts}, indent=2) + "\n",
        encoding="utf-8",
    )


def producer_reference(environment, required=False):
    artifact_id = environment.get("DEVICE_BUILD_ARTIFACT_ID")
    attempt = environment.get("DEVICE_BUILD_ATTEMPT")
    if required or environment.get("GITHUB_ACTIONS") == "true" or artifact_id or attempt:
        if not re.fullmatch(r"[1-9][0-9]*", artifact_id or ""):
            raise ValueError("Missing or invalid producer artifact ID")
        if not re.fullmatch(r"[1-9][0-9]*", attempt or ""):
            raise ValueError("Missing or invalid producer build attempt")
        if not environment.get("GITHUB_RUN_ID"):
            raise ValueError("Missing workflow run ID for producer reference")
        return {"artifact_id": artifact_id, "run_attempt": attempt}
    return None


def verify(bundle, commit, environment):
    producer = producer_reference(environment)
    manifest = json.loads((bundle / "manifest.json").read_text(encoding="utf-8"))
    if manifest.get("schema") != 1 or set(manifest.get("artifacts", {})) != set(APK_FILES):
        raise ValueError("APK manifest must contain exactly the target and instrumentation APKs")
    if manifest["source"].get("commit") != commit:
        raise ValueError("APK source commit does not match the checked-out test scripts")
    if environment.get("GITHUB_RUN_ID") and manifest["source"].get("run_id") != environment["GITHUB_RUN_ID"]:
        raise ValueError("APK workflow run ID does not match GITHUB_RUN_ID")
    if producer and manifest["source"].get("run_attempt") != producer["run_attempt"]:
        raise ValueError("APK producer attempt does not match DEVICE_BUILD_ATTEMPT")
    for name, expected in manifest["artifacts"].items():
        if not re.fullmatch(r"[0-9a-f]{64}", expected) or digest(bundle / name) != expected:
            raise ValueError("APK SHA-256 mismatch: " + name)
    return manifest


def verification_evidence(manifest, environment):
    producer = dict(manifest["source"])
    reference = producer_reference(environment)
    producer["artifact_id"] = reference["artifact_id"] if reference else None
    return {
        "producer": producer,
        "consumer": {"run_id": environment.get("GITHUB_RUN_ID"),
                     "run_attempt": environment.get("GITHUB_RUN_ATTEMPT")},
        "artifacts": manifest["artifacts"],
    }


def instrumentation_result(output, report, exit_code=0):
    """Require a complete status stream; adb can exit zero after a runner/test failure."""
    status = {}
    completed = {}
    totals = set()
    final_codes = []
    errors = []
    last_key = None
    for line in output.replace("\r\n", "\n").splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, separator, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if separator:
                status[key] = value
                last_key = key
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = int(line.split(": ", 1)[1])
            if "numtests" in status:
                totals.add(int(status["numtests"]))
            if code in (0, -1, -2, -3, -4):
                try:
                    index = int(status["current"])
                    if index in completed:
                        errors.append("Duplicate completed test index")
                    completed[index] = (status["class"], status["test"], code, status.get("stack", ""))
                except (KeyError, ValueError):
                    errors.append("Incomplete test status")
            elif code not in (1, 2):
                errors.append("Unknown test status: " + str(code))
            status = {}
            last_key = None
        elif line.startswith("INSTRUMENTATION_CODE: "):
            final_codes.append(int(line.split(": ", 1)[1]))
            last_key = None
        elif line.startswith(("INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:")):
            errors.append(line)
            last_key = None
        elif line.startswith("INSTRUMENTATION_RESULT: "):
            if re.match(r"INSTRUMENTATION_RESULT: (shortMsg|longMsg|deviceFixtureCleanupFailure)=", line):
                errors.append(line)
            last_key = None
        elif last_key is not None:
            status[last_key] += "\n" + line

    if exit_code:
        errors.append("Instrumentation host exit code: " + str(exit_code))
    if final_codes != [-1]:
        errors.append("Instrumentation did not finish with RESULT_OK")
    if len(totals) != 1 or next(iter(totals), 0) <= 0:
        errors.append("Missing or zero test count")
    elif set(completed) != set(range(1, next(iter(totals)) + 1)):
        errors.append("Incomplete instrumentation test run")
    if not any(case[2] in (0, -1, -2) for case in completed.values()):
        errors.append("No tests executed")

    suite = ET.Element("testsuite", name="prebuilt-device-regressions")
    failures = skipped = 0
    for _, (classname, name, code, stack) in sorted(completed.items()):
        case = ET.SubElement(suite, "testcase", classname=classname, name=name)
        if code in (-1, -2):
            failures += 1
            ET.SubElement(case, "failure", message="Instrumentation test failed").text = stack
        elif code in (-3, -4):
            skipped += 1
            ET.SubElement(case, "skipped").text = stack
    if errors:
        case = ET.SubElement(suite, "testcase", classname="instrumentation", name="runner-completion")
        ET.SubElement(case, "error", message="Incomplete or failed instrumentation").text = "\n".join(errors)
    suite.attrib.update(tests=str(len(completed) + bool(errors)), failures=str(failures),
                        skipped=str(skipped), errors=str(int(bool(errors))))
    report.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(report, encoding="utf-8", xml_declaration=True)
    if errors or failures:
        raise ValueError("; ".join(errors) if errors else str(failures) + " device tests failed")
    return len(completed), skipped


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for command in ("prepare", "verify"):
        commands.add_parser(command).add_argument("bundle", type=Path)
    commands.add_parser("producer-reference")
    result = commands.add_parser("result")
    result.add_argument("output", type=Path)
    result.add_argument("report", type=Path)
    result.add_argument("--exit-code", type=int, default=0)
    args = parser.parse_args()
    repository = Path(__file__).resolve().parent.parent
    if args.command == "producer-reference":
        print(json.dumps(producer_reference(os.environ, required=True)))
    elif args.command == "prepare":
        prepare(repository, args.bundle)
    elif args.command == "verify":
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repository, text=True).strip()
        manifest = verify(args.bundle, commit, os.environ)
        print(json.dumps(verification_evidence(manifest, os.environ)))
    else:
        count, skipped = instrumentation_result(args.output.read_text(encoding="utf-8", errors="replace"),
                                                args.report, args.exit_code)
        print(f"Device tests completed: {count}, skipped: {skipped}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError) as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
