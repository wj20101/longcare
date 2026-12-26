"""Exercise the smoke runner and AndroidJUnitRunner status handling without a device."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUNNER = ROOT / ".github/scripts/run-instrumentation-smoke.sh"
ALARM = "com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownBackgroundInitializationTest"
OTHER = "com.ytone.longcare.smoke.MainActivitySmokeTest"


def completed(mode):
    return (f"INSTRUMENTATION_STATUS: realAlarmMode={mode}\r\n"
            "INSTRUMENTATION_STATUS: realAlarmStage=automatic_timeout_verified\r\n"
            "INSTRUMENTATION_STATUS_CODE: 0\r\n")


class RealAlarmSmokeTest(unittest.TestCase):
    def run_smoke(self, output="", *, enabled=True, classes=f"{ALARM},{OTHER}", serial="emulator-5554", **options):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            for name in ("debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"):
                apk = work / "app/build/outputs/apk" / name
                apk.parent.mkdir(parents=True)
                apk.touch()
            adb = work / "adb"
            adb.write_text("""#!/bin/bash
echo "$*" >> calls
case "$*" in
  *"getprop ro.build.version.sdk") echo 36 ;;
  *"getprop sys.boot_completed") echo 1 ;;
  *"pm list instrumentation")
    echo "instrumentation:com.ytone.longcare.core.data.test/Runner (target=com.ytone.longcare.core.data.test)"
    echo "instrumentation:com.ytone.longcare.test/Runner (target=com.ytone.longcare)" ;;
  *"am instrument "*)
    if [[ "$*" == *"runRealAlarm true"* ]]; then cat result; fi
    while [[ "$1" != class ]]; do shift; done
    echo "INSTRUMENTATION_STATUS: class=$2"
    echo "INSTRUMENTATION_STATUS: test=example"
    echo "INSTRUMENTATION_STATUS: numtests=${FAKE_TOTAL:-1}"
    echo "INSTRUMENTATION_STATUS_CODE: ${FAKE_STATUS:-0}"
    echo "OK (1 test)" ;;
esac
""")
            adb.chmod(0o755)
            (work / "result").write_text(output)
            env = dict(PATH=os.environ["PATH"], HOME=directory, ADB_BIN=str(adb),
                       ANDROID_SERIAL=serial, SMOKE_TEST_CLASSES=classes,
                       SMOKE_POST_BOOT_STABILIZATION_SECS="0", **options)
            if enabled:
                env["SMOKE_RUN_REAL_ALARMS"] = "true"
            result = subprocess.run(["bash", str(RUNNER)], cwd=work, env=env,
                                    capture_output=True, text=True, timeout=10)
            return result, (work / "calls").read_text()

    def test_library_apks_use_separate_targets_before_real_alarms(self):
        workflow = (ROOT / ".github/workflows/android-ci.yml").read_text()
        self.assertIn("SMOKE_REQUIRE_ALL_TESTS: 'true'", workflow)
        result, calls = self.run_smoke(
            completed("home") + completed("lock_screen"), SMOKE_REQUIRE_ALL_TESTS="true",
            SMOKE_DATA_TEST_CLASSES="DbLifecycle,DbMigration", SMOKE_PHOTOUPLOAD_TEST_CLASSES="Overlay")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn(f"class {OTHER} com.ytone.longcare.test/Runner", calls)
        for module, tests in (("core/data", ["DbLifecycle", "DbMigration"]), ("feature/photoupload", ["Overlay"])):
            self.assertIn(f":{module.replace('/', ':')}:assembleDebugAndroidTest", workflow)
            apk = f"{module}/build/outputs/apk/androidTest/debug/{module.split('/')[-1]}-debug-androidTest.apk"
            self.assertEqual(1, calls.count(apk))
            for test in tests:
                call = f"class {test} com.ytone.longcare.{module.replace('/', '.')}.test/androidx.test.runner.AndroidJUnitRunner"
                self.assertLess(calls.index(apk), calls.index(call))
                self.assertLess(calls.index(call), calls.index("pm grant"))

    def test_strict_ci_rejects_skipped_and_incomplete_classes_even_with_ok_summary(self):
        for options in (dict(FAKE_STATUS="-3"), dict(FAKE_STATUS="-4"), dict(FAKE_TOTAL="0"), dict(FAKE_TOTAL="2")):
            with self.subTest(options=options):
                result, calls = self.run_smoke(classes=OTHER, SMOKE_REQUIRE_ALL_TESTS="true", **options)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Skipped or incomplete", result.stdout)
                self.assertNotIn("core/data/", calls)
                self.assertNotIn("feature/photoupload/", calls)

    def test_ci_uses_a_separate_emulator_and_report_for_alarms(self):
        workflow = (ROOT / ".github/workflows/android-ci.yml").read_text()
        self.assertIn('needs.select-checks.outputs.alarm_test_class && \'["smoke","alarms"]\' || \'["smoke"]\'', workflow)
        self.assertIn("matrix.suite == 'alarms' && needs.select-checks.outputs.alarm_test_class", workflow)
        self.assertIn("SMOKE_RUN_REAL_ALARMS: ${{ matrix.suite == 'alarms' }}", workflow)
        self.assertIn("instrumentation-${{ matrix.suite }}-reports", workflow)
        result, calls = self.run_smoke(completed("lock_screen") + completed("home"), classes=ALARM,
                                       SMOKE_REQUIRE_ALL_TESTS="true")
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, calls.count(ALARM))
        self.assertNotIn(OTHER, calls)
        self.assertNotIn("core/data/", calls)
        self.assertNotIn("feature/photoupload/", calls)

    def test_combined_local_runs_both_alarms_after_other_classes(self):
        result, calls = self.run_smoke(completed("lock_screen") + completed("home"))
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, calls.count("runRealAlarm true"))
        self.assertEqual(1, calls.count("initializeEmptyDevice true"))
        self.assertEqual(1, calls.count(ALARM))
        for permission in ("POST_NOTIFICATIONS", "SCHEDULE_EXACT_ALARM", "USE_FULL_SCREEN_INTENT"):
            self.assertLess(calls.index(OTHER), calls.index(permission))
            self.assertLess(calls.index(permission), calls.index(ALARM))

    def test_ok_summary_is_insufficient_for_skipped_or_incomplete_alarms(self):
        both = completed("home") + completed("lock_screen")
        for output in ("", completed("home"), completed("lock_screen") * 2,
                       both + "INSTRUMENTATION_STATUS_CODE: -4\n",
                       both.replace("automatic_timeout_verified", "ringing")):
            with self.subTest(output=output):
                result, _ = self.run_smoke(output)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("automatic timeout", result.stdout)

    def test_local_default_and_unrelated_classes_leave_permissions_alone(self):
        for options in (dict(enabled=False), dict(classes=OTHER)):
            with self.subTest(options=options):
                result, calls = self.run_smoke(**options)
                self.assertEqual(0, result.returncode, result.stderr)
                for marker in ("runRealAlarm", "initializeEmptyDevice", "pm grant", "appops set"):
                    self.assertNotIn(marker, calls)

    def test_reject_physical_device_before_install(self):
        result, calls = self.run_smoke(serial="physical-device")
        self.assertNotEqual(0, result.returncode)
        self.assertNotIn("install", calls)
        self.assertNotIn("shell", calls)
