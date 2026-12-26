"""Exercise CI selection in a temporary repository, without Android or network."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
ALARM = "com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownBackgroundInitializationTest"


class SelectionTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.env = {k: v for k, v in os.environ.items()
                    if not k.startswith(("GIT_", "GITHUB_")) and k not in ("BASE_REF", "HEAD_REF")}
        self.env.update(GIT_AUTHOR_NAME="test", GIT_AUTHOR_EMAIL="test@example.invalid",
                        GIT_COMMITTER_NAME="test", GIT_COMMITTER_EMAIL="test@example.invalid")
        self.git("init", "-q")
        (self.root / "seed").touch()
        self.git("add", ".")
        self.git("commit", "-qm", "base")
        self.base = self.git("rev-parse", "HEAD").strip()

    def git(self, *args):
        return subprocess.check_output(["git", "-c", "commit.gpgsign=false", "-c",
                                        "core.hooksPath=/dev/null", *args],
                                       cwd=self.root, env=self.env, text=True)

    def select(self, path=None, **env):
        if path:
            file = self.root / path
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text("fixture")
            self.git("add", ".")
            self.git("commit", "-qm", "change")
        result = subprocess.run(["bash", str(ROOT / "scripts/quality/select_ci_smoke.sh")],
                                cwd=self.root, env=dict(self.env, BASE_REF=self.base, **env),
                                text=True, capture_output=True, check=True)
        return dict(line.split("=", 1) for line in result.stdout.splitlines())

    def test_docs_only(self):
        result = self.select("docs/example.md")
        self.assertEqual("false", result["run_build"])
        self.assertEqual("false", result["run_instrumentation"])

    def test_full_smoke_selects_offline_classes_in_their_own_apks(self):
        manual = {
            "CameraCaptureLifecycleDeviceTest", "DeviceCompatibilitySettingsNavigationTest",
            "HomeDeviceLiveIntegrationTest", "HomeDevicePerformanceTest", "SalesEvaluationLiveResultTest",
            "ServiceCountdownRealSettingsTest", "OrderPhotoProcessRecoveryTest",
        }
        full = self.select(GITHUB_EVENT_NAME="workflow_dispatch")
        for module, key in (("app", "smoke_test_classes"), ("core/data", "data_test_classes"),
                            ("feature/photoupload", "photoupload_test_classes")):
            expected = []
            for path in (ROOT / module / "src/androidTest").rglob("*Test.kt"):
                if path.stem in manual:
                    continue
                package = next(line.split()[1] for line in path.read_text().splitlines()
                               if line.startswith("package "))
                expected.append(f"{package}.{path.stem}")
            selected = full[key].split(",")
            if module == "app":
                self.assertEqual(ALARM, full["alarm_test_class"])
                self.assertNotIn(ALARM, selected)
                selected.append(full["alarm_test_class"])
            self.assertCountEqual(expected, selected, module)

    def test_offline_changes_select_their_regressions_independently(self):
        main = "app/src/main/kotlin/com/ytone/longcare/"
        for path, key, expected in (
            (main + "features/login/ui/LoginScreen.kt", "smoke_test_classes", "LoginScreenAgreementDialogTest"),
            (main + "features/sales/SalesDesignComponents.kt", "smoke_test_classes", "SalesLargeFontLayoutTest"),
            (main + "features/maindashboard/ui/Header.kt", "smoke_test_classes", "TopHeaderAdaptationTest"),
            (main + "features/nursing/vm/NursingViewModel.kt", "smoke_test_classes", "NursingDateDeviceTest"),
            (main + "features/profile/ui/ProfileScreen.kt", "smoke_test_classes", "ProfileScreenComponentsAdaptationTest"),
            (main + "features/servicecomplete/ui/Screen.kt", "smoke_test_classes", "ServiceCompleteReturnDeviceTest"),
            (main + "features/webview/ui/WebViewScreen.kt", "smoke_test_classes", "WebViewTerminationTest"),
            ("core/ui/src/main/kotlin/com/ytone/longcare/core/ui/image/PhotoPreviewDialog.kt",
             "smoke_test_classes", "PhotoPreviewDialogTest"),
            ("app/schemas/db/8.json", "data_test_classes", "LongCareDatabaseMigrationTest"),
            ("core/data/src/main/kotlin/com/ytone/longcare/data/database/dao/OrderDao.kt",
             "data_test_classes", "LongCareDatabaseLifecycleTest"),
            ("feature/photoupload/src/main/Overlay.kt", "photoupload_test_classes", "CameraWatermarkOverlayTest"),
        ):
            with self.subTest(path=path):
                self.base = self.git("rev-parse", "HEAD").strip()
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn(expected, result[key])
                self.assertEqual("", result["alarm_test_class"])
                for other in {"data_test_classes", "photoupload_test_classes"} - {key}:
                    self.assertEqual("", result[other])

    def test_business_logic_builds_without_device(self):
        result = self.select("core/data/src/main/Repository.kt")
        self.assertEqual("true", result["run_build"])
        self.assertEqual("false", result["run_instrumentation"])

    def test_ci_and_platform_changes_run_real_smoke(self):
        for path in (".github/workflows/android-ci.yml", ".github/scripts/run-instrumentation-smoke.sh",
                     "scripts/quality/select_ci_smoke.sh", ".github/actions/android-build-env/action.yml",
                     "app/src/main/AndroidManifest.xml", "gradle/libs.versions.toml"):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn("MainActivitySmokeTest", result["smoke_test_classes"])
                self.assertIn("CountdownAlarmPermissionFallbackIntegrationTest", result["smoke_test_classes"])
                self.assertIn("AlarmRingtonePlaybackIntegrationTest", result["smoke_test_classes"])
                self.assertEqual(ALARM, result["alarm_test_class"])
                self.assertNotIn("ExampleInstrumentedTest", result["smoke_test_classes"])
                self.assertNotIn("HomeDevicePerformanceTest", result["smoke_test_classes"])

    def test_manual_and_missing_base_never_skip(self):
        for env in ({"GITHUB_EVENT_NAME": "workflow_dispatch"}, {"BASE_REF": "missing"}):
            with self.subTest(env=env):
                options = dict(self.env, BASE_REF=self.base)
                options.update(env)
                output = subprocess.check_output(["bash", str(ROOT / "scripts/quality/select_ci_smoke.sh")],
                                                 cwd=self.root, env=options, text=True)
                self.assertIn("run_build=true", output)
                self.assertIn("run_instrumentation=true", output)
                self.assertIn("AmapContinuousRecoveryTest", output)
                self.assertIn("CountdownAlarmPermissionFallbackIntegrationTest", output)
                self.assertIn("AlarmRingtonePlaybackIntegrationTest", output)
                self.assertIn("ServiceCountdownBackgroundInitializationTest", output)
                self.assertNotIn("HomeDevicePerformanceTest", output)

    def test_webview_and_navigation_have_relevant_tests(self):
        result = self.select("app/src/main/kotlin/com/ytone/longcare/platform/webview/NativeBridge.kt")
        self.assertIn("NativeWebViewCloseBridgeTest", result["smoke_test_classes"])
        self.assertIn("WebViewPresentationTest", result["smoke_test_classes"])
        result = self.select("app/src/main/kotlin/com/ytone/longcare/navigation/AppNavigator.kt")
        self.assertIn("Navigation3StateTest", result["smoke_test_classes"])

    def test_live_test_is_not_auto_selected(self):
        result = self.select("app/src/androidTest/kotlin/com/ytone/longcare/features/sales/SalesEvaluationLiveResultTest.kt")
        self.assertEqual("true", result["run_instrumentation"])
        self.assertNotIn("SalesEvaluationLiveResultTest", result["smoke_test_classes"])

    def test_countdown_changes_include_permission_flow_regression(self):
        result = self.select("app/src/main/kotlin/com/ytone/longcare/features/countdown/manager/CountdownNotificationManager.kt")
        self.assertIn("ServiceCountdownPermissionFlowTest", result["smoke_test_classes"])
        self.assertEqual(ALARM, result["alarm_test_class"])
        self.assertNotIn(ALARM, result["smoke_test_classes"])
        self.assertIn("CountdownAlarmPermissionFallbackIntegrationTest", result["smoke_test_classes"])
        self.assertIn("AlarmRingtonePlaybackIntegrationTest", result["smoke_test_classes"])
        self.assertIn("BackgroundSettingsDialogTest", result["smoke_test_classes"])
        result = self.select("app/src/androidTest/kotlin/com/ytone/longcare/features/servicecountdown/ui/ServiceCountdownPermissionFlowTest.kt")
        self.assertIn("ServiceCountdownPermissionFlowTest", result["smoke_test_classes"])

    def test_nfc_ingress_and_lifecycle_changes_select_native_card_regression(self):
        for path in [
            "app/src/main/kotlin/com/ytone/longcare/MainActivity.kt",
            "core/common/src/main/kotlin/com/ytone/longcare/common/utils/NfcManager.kt",
            "core/common/src/main/kotlin/com/ytone/longcare/common/event/AppEventBus.kt",
            "app/src/main/kotlin/com/ytone/longcare/features/nfc/ui/NfcWorkflowEffects.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/features/nfc/NfcIntentLifecycleDeviceTest.kt",
        ]:
            with self.subTest(path=path):
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn("NfcIntentLifecycleDeviceTest", result["smoke_test_classes"])

    def test_alarm_activity_selects_background_and_lock_screen_delivery(self):
        result = self.select("app/src/main/kotlin/com/ytone/longcare/presentation/countdown/CountdownAlarmActivity.kt")
        self.assertEqual("true", result["run_instrumentation"])
        self.assertEqual(ALARM, result["alarm_test_class"])

    def test_alarm_fallback_test_change_selects_its_own_class(self):
        result = self.select("app/src/androidTest/kotlin/com/ytone/longcare/features/countdown/manager/CountdownAlarmPermissionFallbackIntegrationTest.kt")
        self.assertEqual("true", result["run_instrumentation"])
        self.assertIn("CountdownAlarmPermissionFallbackIntegrationTest", result["smoke_test_classes"])
        self.assertIn("AlarmRingtonePlaybackIntegrationTest", result["smoke_test_classes"])

    def test_home_physical_performance_probe_remains_opt_in(self):
        result = self.select("app/src/androidTest/kotlin/com/ytone/longcare/features/maindashboard/ui/HomeDevicePerformanceTest.kt")
        self.assertEqual("true", result["run_instrumentation"])
        self.assertIn("HomeDeviceStatusCardTest", result["smoke_test_classes"])
        self.assertNotIn("HomeDevicePerformanceTest", result["smoke_test_classes"])

    def test_alarm_playback_changes_select_offline_real_player_regression(self):
        for path in (
            "app/src/main/kotlin/com/ytone/longcare/features/countdown/service/AlarmRingtoneService.kt",
            "app/src/main/kotlin/com/ytone/longcare/features/countdown/service/AlarmRingtonePlaybackController.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/features/countdown/service/AlarmRingtonePlaybackIntegrationTest.kt",
        ):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn("AlarmRingtonePlaybackIntegrationTest", result["smoke_test_classes"])
                self.assertEqual(ALARM, result["alarm_test_class"])
                self.assertNotIn("HomeDevicePerformanceTest", result["smoke_test_classes"])

    def test_home_changes_include_device_card_and_polling_regression(self):
        for path in (
            "feature/home/src/main/kotlin/com/ytone/longcare/features/home/vm/HomeDeviceViewModel.kt",
            "app/src/main/kotlin/com/ytone/longcare/features/maindashboard/ui/MainDashboardScreen.kt",
            "app/src/main/kotlin/com/ytone/longcare/features/home/ui/HomeScreenContentSections.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/features/maindashboard/ui/HomeDeviceStatusCardTest.kt",
            "app/src/main/res/values/home_device.xml",
            "app/src/main/res/values-night/home_device.xml",
            "app/src/main/res/drawable/home_ic_zhichi_device.xml",
            "app/src/main/res/drawable-xxxhdpi/home_ic_zhichi_device.png",
        ):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn("HomeDeviceStatusCardTest", result["smoke_test_classes"])

    def test_background_settings_changes_include_dialog_regression(self):
        for path in (
            "core/common/src/main/kotlin/com/ytone/longcare/common/utils/DeviceCompatibilityHelper.kt",
            "core/ui/src/main/kotlin/com/ytone/longcare/core/ui/permission/BackgroundSettingsDialog.kt",
            "app/src/main/kotlin/com/ytone/longcare/features/selectservice/ui/SelectServiceScreen.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/core/ui/permission/BackgroundSettingsDialogTest.kt",
        ):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertIn("BackgroundSettingsDialogTest", result["smoke_test_classes"])

    def test_location_permission_changes_include_denial_regression(self):
        for path in (
            "core/ui/src/main/kotlin/com/ytone/longcare/common/utils/UnifiedPermissionHelper.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/platform/location/LocationPermissionUiTest.kt",
        ):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertIn("LocationPermissionUiTest", result["smoke_test_classes"])

    def test_location_sampling_changes_include_offline_sdk_recovery(self):
        for path in (
            "feature/location/src/main/kotlin/com/ytone/longcare/features/location/manager/ContinuousAmapLocationManager.kt",
            "feature/location/src/main/kotlin/com/ytone/longcare/features/location/tracker/LocationEventTracker.kt",
            "app/src/androidTest/kotlin/com/ytone/longcare/platform/location/AmapContinuousRecoveryTest.kt",
        ):
            with self.subTest(path=path):
                result = self.select(path)
                self.assertEqual("true", result["run_instrumentation"])
                self.assertIn("AmapContinuousRecoveryTest", result["smoke_test_classes"])


if __name__ == "__main__":
    unittest.main()
