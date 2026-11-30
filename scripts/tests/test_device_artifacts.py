import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET


SCRIPTS = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location("device_artifacts", SCRIPTS / "device-artifacts.py")
ARTIFACTS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ARTIFACTS)


def result_stream(code=0, count=1, final=-1):
    return ("INSTRUMENTATION_STATUS: class=example.RegressionTest\n"
            "INSTRUMENTATION_STATUS: test=resourceCleanup\n"
            "INSTRUMENTATION_STATUS: current=1\n"
            f"INSTRUMENTATION_STATUS: numtests={count}\n"
            f"INSTRUMENTATION_STATUS_CODE: {code}\n"
            f"INSTRUMENTATION_CODE: {final}\n")


class DeviceArtifactTest(unittest.TestCase):
    def environment(self, producer_attempt="3", consumer_attempt="3", artifact_id="101"):
        return {"GITHUB_ACTIONS": "true", "GITHUB_RUN_ID": "12", "GITHUB_RUN_ATTEMPT": consumer_attempt,
                "DEVICE_BUILD_ARTIFACT_ID": artifact_id, "DEVICE_BUILD_ATTEMPT": producer_attempt}

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.bundle = self.root / "bundle"
        source = self.root / "build/ci-evidence/run.json"
        source.parent.mkdir(parents=True)
        source.write_text(json.dumps({"commit": "commit-a", "run_id": "12", "run_attempt": "3"}), encoding="utf-8")
        for name, relative in ARTIFACTS.APK_FILES.items():
            path = self.root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"synthetic apk: " + name.encode())
        ARTIFACTS.prepare(self.root, self.bundle)

    def test_pair_verifies_and_either_modified_apk_is_rejected(self):
        environment = self.environment()
        ARTIFACTS.verify(self.bundle, "commit-a", environment)
        for name in ARTIFACTS.APK_FILES:
            with self.subTest(name=name):
                path = self.bundle / name
                original = path.read_bytes()
                path.write_bytes(original + b"changed")
                with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                    ARTIFACTS.verify(self.bundle, "commit-a", environment)
                path.write_bytes(original)

    def test_different_commit_workflow_or_producer_attempt_is_rejected(self):
        other_run = dict(self.environment(), GITHUB_RUN_ID="13")
        for commit, environment in (("commit-b", self.environment()), ("commit-a", other_run),
                                    ("commit-a", self.environment(producer_attempt="4"))):
            with self.subTest(commit=commit, environment=environment), self.assertRaises(ValueError):
                ARTIFACTS.verify(self.bundle, commit, environment)

    def test_device_only_rerun_uses_original_producer_and_records_consumer_separately(self):
        environment = self.environment(consumer_attempt="4")
        manifest = ARTIFACTS.verify(self.bundle, "commit-a", environment)
        evidence = ARTIFACTS.verification_evidence(manifest, environment)
        self.assertEqual("3", evidence["producer"]["run_attempt"])
        self.assertEqual("101", evidence["producer"]["artifact_id"])
        self.assertEqual("4", evidence["consumer"]["run_attempt"])

    def test_full_rerun_selects_the_new_producer_and_rejects_old_bundle(self):
        environment = self.environment(producer_attempt="4", consumer_attempt="4", artifact_id="102")
        with self.assertRaisesRegex(ValueError, "producer attempt"):
            ARTIFACTS.verify(self.bundle, "commit-a", environment)
        source = self.root / "build/ci-evidence/run.json"
        metadata = json.loads(source.read_text(encoding="utf-8"))
        metadata["run_attempt"] = "4"
        source.write_text(json.dumps(metadata), encoding="utf-8")
        ARTIFACTS.prepare(self.root, self.bundle)
        evidence = ARTIFACTS.verification_evidence(ARTIFACTS.verify(self.bundle, "commit-a", environment), environment)
        self.assertEqual("102", evidence["producer"]["artifact_id"])
        self.assertEqual("4", evidence["producer"]["run_attempt"])

    def test_ci_requires_a_valid_explicit_producer_reference(self):
        for changes in ({"DEVICE_BUILD_ARTIFACT_ID": ""}, {"DEVICE_BUILD_ARTIFACT_ID": "0"},
                        {"DEVICE_BUILD_ARTIFACT_ID": "101,102"}, {"DEVICE_BUILD_ATTEMPT": ""},
                        {"DEVICE_BUILD_ATTEMPT": "0"}, {"GITHUB_RUN_ID": ""}):
            environment = dict(self.environment(), **changes)
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                ARTIFACTS.verify(self.bundle, "commit-a", environment)

    def test_missing_pair_or_apk_is_rejected(self):
        (self.bundle / "app-r1test-androidTest.apk").unlink()
        with self.assertRaises(OSError):
            ARTIFACTS.verify(self.bundle, "commit-a", {})

    def test_success_emits_junit_report(self):
        report = self.root / "junit.xml"
        self.assertEqual((1, 0), ARTIFACTS.instrumentation_result(result_stream(), report))
        self.assertEqual("1", ET.parse(report).getroot().get("tests"))

    def test_failure_is_rejected_even_when_adb_exits_zero(self):
        for code in (-1, -2):
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, "device tests failed"):
                ARTIFACTS.instrumentation_result(result_stream(code), self.root / "junit.xml", 0)
            self.assertEqual("1", ET.parse(self.root / "junit.xml").getroot().get("failures"))

    def test_crash_incomplete_zero_duplicate_and_all_skipped_runs_are_rejected(self):
        streams = ["INSTRUMENTATION_CODE: 0\n", "INSTRUMENTATION_CODE: -1\n",
                   result_stream(count=0), result_stream(count=2), result_stream(final=0),
                   result_stream(-3), result_stream(-4), result_stream() * 2,
                   result_stream() + "INSTRUMENTATION_FAILED: Process crashed\n",
                   result_stream() + "INSTRUMENTATION_RESULT: deviceFixtureCleanupFailure=IOException\n"]
        for stream in streams:
            with self.subTest(stream=stream), self.assertRaises(ValueError):
                ARTIFACTS.instrumentation_result(stream, self.root / "junit.xml")

    def test_timeout_with_partial_success_still_fails(self):
        with self.assertRaisesRegex(ValueError, "host exit code: 124"):
            ARTIFACTS.instrumentation_result(result_stream(), self.root / "junit.xml", 124)


class DeviceScriptTest(unittest.TestCase):
    def test_prebuilt_script_installs_verified_inputs_and_propagates_test_failure(self):
        bash = shutil.which("bash")
        if not bash:
            self.skipTest("bash is not available")
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "scripts").mkdir()
            (root / "bin").mkdir()
            for name in ("run-device-regressions.sh", "device-artifacts.py"):
                shutil.copyfile(SCRIPTS / name, root / "scripts" / name)
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            subprocess.run(["git", "-C", str(root), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                            "commit", "--allow-empty", "-qm", "fixture"], check=True)
            commit = subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
            source = root / "build/ci-evidence/run.json"
            source.parent.mkdir(parents=True)
            source.write_text(json.dumps({"commit": commit}), encoding="utf-8")
            for name, relative in ARTIFACTS.APK_FILES.items():
                path = root / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(name.encode())
            ARTIFACTS.prepare(root, root / "build/device-apks")
            fake_adb = root / "bin/adb"
            fake_adb.write_text("""#!/usr/bin/env bash
printf '%s\\n' "$*" >> adb-calls.txt
if [ "$1" = devices ]; then
  printf 'List of devices attached\\n%s device\\n' "${FIXTURE_DEVICE:-emulator-5554}"
  exit 0
fi
shift 2
case "$1 $2" in
  'shell am') cat instrumentation-fixture.txt ;;
  'shell getprop') echo fixture ;;
  'shell pm') echo package:/data/app/fixture/base.apk ;;
esac
exit 0
""", encoding="utf-8", newline="\n")
            fake_adb.chmod(0o755)
            environment = {key: value for key, value in os.environ.items()
                           if key not in ("GITHUB_ACTIONS", "GITHUB_RUN_ID", "GITHUB_RUN_ATTEMPT",
                                          "DEVICE_BUILD_ARTIFACT_ID", "DEVICE_BUILD_ATTEMPT")}
            environment.update(PATH=str(root / "bin") + os.pathsep + os.environ["PATH"],
                               PYTHON_BIN=shutil.which("python3") or shutil.which("python"))
            fixture = root / "instrumentation-fixture.txt"
            for code in (0, -2):
                fixture.write_text(result_stream(code), encoding="utf-8")
                result = subprocess.run([bash, "scripts/run-device-regressions.sh"], cwd=root, env=environment,
                                        capture_output=True, text=True, timeout=30)
                self.assertEqual(code == 0, result.returncode == 0, result.stdout + result.stderr)
            calls = (root / "adb-calls.txt").read_text(encoding="utf-8")
            self.assertIn("install -r -t build/device-apks/app-r1test.apk", calls)
            self.assertIn("install -r -t build/device-apks/app-r1test-androidTest.apk", calls)
            self.assertIn("shell am instrument -w -r", calls)
            (root / "adb-calls.txt").unlink()
            fixture.write_text(result_stream(), encoding="utf-8")
            ci_environment = dict(environment, GITHUB_ACTIONS="true", GITHUB_RUN_ID="12", GITHUB_RUN_ATTEMPT="2")
            refused = subprocess.run([bash, "scripts/run-device-regressions.sh"], cwd=root, env=ci_environment,
                                     capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, refused.returncode)
            self.assertFalse((root / "adb-calls.txt").exists())
            manifest_path = root / "build/device-apks/manifest.json"
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            manifest["source"].update(run_id="12", run_attempt="1")
            manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
            ci_environment.update(DEVICE_BUILD_ARTIFACT_ID="101", DEVICE_BUILD_ATTEMPT="1")
            rerun = subprocess.run([bash, "scripts/run-device-regressions.sh"], cwd=root, env=ci_environment,
                                   capture_output=True, text=True, timeout=30)
            self.assertEqual(0, rerun.returncode, rerun.stdout + rerun.stderr)
            evidence = [json.loads(path.read_text(encoding="utf-8"))
                        for path in (root / "build/device-evidence").glob("*/apk-verification.json")]
            rerun_evidence = [item for item in evidence if item["consumer"]["run_attempt"] == "2"]
            self.assertEqual(1, len(rerun_evidence))
            self.assertEqual("1", rerun_evidence[0]["producer"]["run_attempt"])
            self.assertEqual("101", rerun_evidence[0]["producer"]["artifact_id"])
            (root / "adb-calls.txt").unlink()
            environment["FIXTURE_DEVICE"] = "physical-device"
            refused = subprocess.run([bash, "scripts/run-device-regressions.sh"], cwd=root, env=environment,
                                     capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, refused.returncode)
            self.assertNotIn("uninstall", (root / "adb-calls.txt").read_text())
            (root / "adb-calls.txt").unlink()
            (root / "build/device-apks/app-r1test.apk").write_bytes(b"tampered")
            refused = subprocess.run([bash, "scripts/run-device-regressions.sh"], cwd=root, env=environment,
                                     capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, refused.returncode)
            self.assertFalse((root / "adb-calls.txt").exists())


if __name__ == "__main__":
    unittest.main()
