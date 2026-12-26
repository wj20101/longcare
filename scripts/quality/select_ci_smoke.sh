#!/usr/bin/env bash
set -euo pipefail

# Run from the checkout root. Only device-test selection is incremental; JVM tests are not.
base="${BASE_REF:-}"
head="${HEAD_REF:-HEAD}"
run_build=false
run_instrumentation=false
classes=(com.ytone.longcare.smoke.MainActivitySmokeTest)
data_classes=""
photo_classes=""
add_class() {
  local candidate="$1" existing
  run_instrumentation=true
  for existing in "${classes[@]}"; do
    [[ "$existing" == "$candidate" ]] && return 0
  done
  classes+=("$candidate")
}
navigation_tests() {
  add_class com.ytone.longcare.navigation.Navigation3StateTest
  add_class com.ytone.longcare.navigation.ServiceCompleteReturnDeviceTest
}
webview_tests() {
  add_class com.ytone.longcare.platform.webview.NativeWebViewCloseBridgeTest
  add_class com.ytone.longcare.platform.webview.WebViewPresentationTest
  add_class com.ytone.longcare.platform.webview.WebViewCloseBridgeTest
  add_class com.ytone.longcare.platform.webview.WebViewTerminationTest
}
login_tests() {
  add_class com.ytone.longcare.features.login.ui.LoginAgreementConsentRowTest
  add_class com.ytone.longcare.features.login.ui.LoginCardDiagnosticsDeviceTest
  add_class com.ytone.longcare.features.login.ui.LoginLogoIsolationTest
  add_class com.ytone.longcare.features.login.ui.LoginScreenAgreementDialogTest
}
dashboard_tests() {
  add_class com.ytone.longcare.features.maindashboard.ui.HomeDeviceStatusCardTest
  add_class com.ytone.longcare.features.maindashboard.ui.DashboardGridCompactModeTest
  add_class com.ytone.longcare.features.maindashboard.ui.TopHeaderAdaptationTest
}
sales_tests() {
  add_class com.ytone.longcare.features.sales.SalesEvaluationMockFlowTest
  add_class com.ytone.longcare.features.sales.SalesCustomerDetailScreenTest
  add_class com.ytone.longcare.features.sales.SalesCustomerSearchScreenTest
  add_class com.ytone.longcare.features.sales.SalesEvaluationCopyTest
  add_class com.ytone.longcare.features.sales.SalesEvaluationDesignTest
  add_class com.ytone.longcare.features.sales.SalesLargeFontLayoutTest
  add_class com.ytone.longcare.features.sales.SalesReminderScreensTest
  add_class com.ytone.longcare.features.sales.SalesSubmitSuccessScreenTest
}
database_tests() {
  run_instrumentation=true
  data_classes="com.ytone.longcare.di.LongCareDatabaseLifecycleTest,com.ytone.longcare.di.LongCareDatabaseMigrationTest"
}
watermark_tests() {
  run_instrumentation=true
  photo_classes="com.ytone.longcare.features.photoupload.ui.CameraWatermarkOverlayTest"
}
all_smoke() {
  run_build=true
  navigation_tests
  webview_tests
  login_tests
  dashboard_tests
  sales_tests
  database_tests
  watermark_tests
  add_class com.ytone.longcare.core.ui.image.PhotoPreviewDialogTest
  add_class com.ytone.longcare.features.nursing.ui.NursingDateDeviceTest
  add_class com.ytone.longcare.features.profile.ui.ProfileScreenComponentsAdaptationTest
  add_class com.ytone.longcare.features.service.ServiceTimeNotificationIntegrationTest
  add_class com.ytone.longcare.features.countdown.manager.CountdownAlarmPermissionFallbackIntegrationTest
  add_class com.ytone.longcare.features.countdown.service.AlarmRingtonePlaybackIntegrationTest
  add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownPermissionFlowTest
  add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownDialogsTest
  add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownBackgroundInitializationTest
  add_class com.ytone.longcare.core.ui.permission.BackgroundSettingsDialogTest
  add_class com.ytone.longcare.platform.location.LocationPermissionUiTest
  add_class com.ytone.longcare.platform.location.AmapContinuousRecoveryTest
  add_class com.ytone.longcare.features.nfc.NfcIntentLifecycleDeviceTest
}

if [[ "${GITHUB_EVENT_NAME:-}" == workflow_dispatch ]]; then
  all_smoke
else
  if [[ -z "$base" && -n "${GITHUB_BASE_REF:-}" ]]; then base="origin/${GITHUB_BASE_REF}"; fi
  if [[ -z "$base" ]] || ! git rev-parse --verify "${base}^{commit}" >/dev/null 2>&1; then
    all_smoke
  elif ! changed="$(git diff --name-only "$base...$head")"; then
    all_smoke
  else
    while IFS= read -r file; do
      [[ -z "$file" ]] && continue
      case "$file" in
        *.md|docs/*) continue ;;
      esac
      run_build=true
      case "$file" in
        .github/workflows/android-ci.yml|.github/actions/*|.github/scripts/*|scripts/quality/select_ci_smoke.sh|scripts/quality/enable_kvm.sh|scripts/quality/run_ci_checks.sh|scripts/quality/run_jvm_tests.sh|*build.gradle.kts|settings.gradle.kts|constants.gradle.kts|gradle.properties|gradle/*|build-logic/*|app/src/main/AndroidManifest.xml|baselineprofile/*)
          all_smoke ;;
        app/src/main/*/com/ytone/longcare/MainActivity.kt|app/src/main/*/com/ytone/longcare/features/nfc/*|app/src/main/*/com/ytone/longcare/platform/nfc/*|core/common/src/*/com/ytone/longcare/common/utils/Nfc*|core/common/src/*/com/ytone/longcare/common/event/*|app/src/androidTest/*/com/ytone/longcare/features/nfc/*)
          add_class com.ytone.longcare.features.nfc.NfcIntentLifecycleDeviceTest ;;
        app/src/test/*|core/ui/src/test/*|feature/photoupload/src/test/*)
          continue ;;
        app/src/*/com/ytone/longcare/navigation/*|app/src/*/com/ytone/longcare/features/servicecomplete/*)
          navigation_tests ;;
        app/src/*/com/ytone/longcare/*webview/*|app/src/main/*/com/ytone/longcare/privacy/*)
          webview_tests ;;
        app/src/*/com/ytone/longcare/features/login/*|feature/carddiagnostics/*|feature/login/*)
          login_tests ;;
        app/src/*/com/ytone/longcare/features/nursing/*)
          add_class com.ytone.longcare.features.nursing.ui.NursingDateDeviceTest ;;
        app/src/*/com/ytone/longcare/features/profile/*)
          add_class com.ytone.longcare.features.profile.ui.ProfileScreenComponentsAdaptationTest ;;
        core/ui/src/*/com/ytone/longcare/core/ui/image/*|app/src/androidTest/*/com/ytone/longcare/core/ui/image/*)
          add_class com.ytone.longcare.core.ui.image.PhotoPreviewDialogTest ;;
        core/data/src/main/*/data/database/*|core/data/src/main/*/di/DatabaseModule.kt|core/data/src/androidTest/*|app/schemas/*)
          database_tests ;;
        feature/photoupload/*|app/src/main/*/com/ytone/longcare/features/photoupload/*)
          watermark_tests ;;
        app/src/main/*/com/ytone/longcare/features/home/*|app/src/main/*/com/ytone/longcare/features/maindashboard/*|feature/home/*|app/src/androidTest/*/com/ytone/longcare/features/maindashboard/*|app/src/main/res/values*/home_device.xml|app/src/main/res/drawable*/home_ic_zhichi_device.*)
          dashboard_tests ;;
        app/src/androidTest/*/com/ytone/longcare/platform/location/AmapContinuousRecoveryTest.kt)
          add_class com.ytone.longcare.platform.location.AmapContinuousRecoveryTest ;;
        core/ui/src/main/*/com/ytone/longcare/common/utils/UnifiedPermissionHelper.kt|app/src/androidTest/*/com/ytone/longcare/platform/location/*)
          add_class com.ytone.longcare.platform.location.LocationPermissionUiTest ;;
        core/common/src/*/com/ytone/longcare/common/utils/DeviceCompatibilityHelper*|core/common/src/main/res/*|core/ui/src/main/*/com/ytone/longcare/core/ui/permission/*|core/ui/src/main/res/*|app/src/main/*/com/ytone/longcare/features/selectservice/*|app/src/androidTest/*/com/ytone/longcare/core/ui/permission/*)
          add_class com.ytone.longcare.core.ui.permission.BackgroundSettingsDialogTest ;;
        app/src/main/*/com/ytone/longcare/presentation/countdown/*|app/src/androidTest/*/com/ytone/longcare/presentation/countdown/*)
          add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownBackgroundInitializationTest ;;
        app/src/main/*/com/ytone/longcare/features/service/*|app/src/main/*/com/ytone/longcare/features/servicecountdown/*|app/src/main/*/com/ytone/longcare/features/countdown/*|feature/servicecountdown/*|feature/location/*|app/src/androidTest/*/com/ytone/longcare/features/service/*|app/src/androidTest/*/com/ytone/longcare/features/servicecountdown/*|app/src/androidTest/*/com/ytone/longcare/features/countdown/*)
          add_class com.ytone.longcare.features.service.ServiceTimeNotificationIntegrationTest
          add_class com.ytone.longcare.features.countdown.manager.CountdownAlarmPermissionFallbackIntegrationTest
          add_class com.ytone.longcare.features.countdown.service.AlarmRingtonePlaybackIntegrationTest
          add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownPermissionFlowTest
          add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownDialogsTest
          add_class com.ytone.longcare.features.servicecountdown.ui.ServiceCountdownBackgroundInitializationTest
          add_class com.ytone.longcare.platform.location.AmapContinuousRecoveryTest
          add_class com.ytone.longcare.core.ui.permission.BackgroundSettingsDialogTest ;;
        app/src/*/com/ytone/longcare/features/sales/*)
          sales_tests ;;
        app/src/main/*/com/ytone/longcare/platform/*|app/src/main/*/com/ytone/longcare/app/*|app/src/main/res/*|app/src/androidTest/*)
          run_instrumentation=true ;;
      esac
    done <<< "$changed"
  fi
fi
echo "run_build=$run_build"
echo "run_instrumentation=$run_instrumentation"
echo "smoke_test_classes=$(IFS=,; echo "${classes[*]}")"
echo "data_test_classes=$data_classes"
echo "photoupload_test_classes=$photo_classes"
