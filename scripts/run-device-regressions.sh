#!/usr/bin/env bash
# Run inside android-emulator-runner, against its single disposable emulator.
set -euo pipefail

bundle="${1:-build/device-apks}"
python_bin="${PYTHON_BIN:-python3}"
# Verify before changing packages. This script only installs the main job's prebuilt APK pair.
verification=$("$python_bin" scripts/device-artifacts.py verify "$bundle")

mapfile -t attached_devices < <(adb devices | tr -d '\r' | awk 'NR > 1 && NF >= 2 {print $1 " " $2}')
if [ "${#attached_devices[@]}" -ne 1 ]; then
  echo 'Device regressions require exactly one connected emulator; refusing package changes.' >&2
  exit 2
fi
if [[ "${attached_devices[0]}" =~ ^(emulator-[0-9]+)[[:space:]]device$ ]]; then
  device_serial="${BASH_REMATCH[1]}"
else
  echo 'Device regressions accept only an online emulator-* device; refusing package changes.' >&2
  exit 2
fi
export ANDROID_SERIAL="$device_serial"
device_adb() { adb -s "$device_serial" "$@"; }

evidence_root=build/device-evidence
mkdir -p "$evidence_root"
# Keep previous attempts intact without mixing their failure files with this run's metadata.
evidence=$(mktemp -d "$evidence_root/run-XXXXXXXX")
printf 'Device regression evidence: %s\n' "$evidence"
cp "$bundle/manifest.json" "$evidence/apk-manifest.json"
printf '%s\n' "$verification" > "$evidence/apk-verification.json"
# Only these disposable packages are touched. This also prevents a previous test's screenshot from
# being mistaken for evidence from this run when a local emulator is deliberately reused.
device_adb uninstall com.nezhahq.agent.r1test.test >/dev/null 2>&1 || true
device_adb uninstall com.nezhahq.agent.r1test >/dev/null 2>&1 || true
{
  git rev-parse HEAD
  printf 'API: '
  device_adb shell getprop ro.build.version.sdk
  printf 'Build: '
  device_adb shell getprop ro.build.fingerprint
} > "$evidence/run.txt"

collect_evidence() {
  result=$?
  trap - EXIT
  device_adb pull /sdcard/Android/data/com.nezhahq.agent.r1test/files/device-evidence "$evidence/" >/dev/null 2>&1 || true
  if [ "$result" -ne 0 ]; then
    device_adb logcat -d -v threadtime > "$evidence/logcat.txt" 2>&1 || true
    device_adb exec-out screencap -p > "$evidence/failure.png" 2>/dev/null || true
  fi
  # Pull evidence before removing the isolated test packages.
  device_adb uninstall com.nezhahq.agent.r1test.test >/dev/null 2>&1 || true
  device_adb uninstall com.nezhahq.agent.r1test >/dev/null 2>&1 || true
  exit "$result"
}
trap collect_evidence EXIT

device_adb logcat -c
device_adb install -r -t "$bundle/app-r1test.apk"
device_adb install -r -t "$bundle/app-r1test-androidTest.apk"
device_adb shell pm path com.nezhahq.agent.r1test > "$evidence/installed-target.txt"
device_adb shell pm path com.nezhahq.agent.r1test.test > "$evidence/installed-test.txt"
# adb's exit status alone does not describe JUnit failures or fixture-cleanup failures.
set +e
timeout --signal=TERM --kill-after=30s 15m adb -s "$device_serial" shell am instrument -w -r \
  -e timeout_msec 60000 com.nezhahq.agent.r1test.test/com.nezhahq.agent.device.DeviceTestRunner \
  | tee "$evidence/instrumentation.txt"
instrumentation_status=("${PIPESTATUS[@]}")
set -e
if [ "${instrumentation_status[1]}" -ne 0 ]; then
  exit "${instrumentation_status[1]}"
fi
"$python_bin" scripts/device-artifacts.py result "$evidence/instrumentation.txt" "$evidence/junit.xml" \
  --exit-code "${instrumentation_status[0]}"
