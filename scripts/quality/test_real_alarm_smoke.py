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
    def run_smoke(self, output="", *, enabled=True, classes=f"{ALARM},{OTHER}", serial="emulator-5554"):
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
  *"pm list instrumentation") echo "instrumentation:com.ytone.longcare.test/Runner (target=com.ytone.longcare)" ;;
  *"am instrument "*)
    if [[ "$*" == *"runRealAlarm true"* ]]; then cat result; fi
    echo "OK (8 tests)" ;;
esac
""")
            adb.chmod(0o755)
            (work / "result").write_text(output)
            env = dict(PATH=os.environ["PATH"], HOME=directory, ADB_BIN=str(adb),
                       ANDROID_SERIAL=serial, SMOKE_TEST_CLASSES=classes,
                       SMOKE_POST_BOOT_STABILIZATION_SECS="0")
            if enabled:
                env["SMOKE_RUN_REAL_ALARMS"] = "true"
            result = subprocess.run(["bash", str(RUNNER)], cwd=work, env=env,
                                    capture_output=True, text=True, timeout=10)
            return result, (work / "calls").read_text()

    def test_ci_runs_both_alarms_after_other_classes(self):
        workflow = (ROOT / ".github/workflows/android-ci.yml").read_text()
        self.assertIn("SMOKE_RUN_REAL_ALARMS: 'true'", workflow)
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
