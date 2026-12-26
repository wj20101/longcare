# CI、质量门禁与发布

最后核对：2026-10-15（共享构建 Action 升级；本地验证与线上结果分别验收）

本文描述当前脚本和 GitHub Actions 的实际行为。门禁名称/Owner 元数据以 `scripts/quality/quality_gate_registry.json` 为准；是否真正执行则以对应 workflow 和 runner 脚本为准。

## 分层

| 层级 | 目的 | 是否阻断 |
|---|---|---|
| `local-fast` | 提交前快速发现新增 legacy 文件和架构/模块边界回退 | 本地命令失败 |
| `ci-required` | 普通 PR/Push 的构建、Lint、架构和 workflow 治理 | Android CI 阻断 |
| `release-required` | 导出组件、厂商 SDK、签名、生产配置和发布产物安全 | Release 阻断 |
| `observability-only` | 构建基线、质量快照、CI 健康趋势 | 报告本身不直接定义合并策略 |

## 本地入口

`scripts/quality/preflight_local.sh` 是开发者入口：

| 命令 | 实际执行 |
|---|---|
| `bash scripts/quality/preflight_local.sh` | `local-fast` |
| `... --changed-only` | 使用可靠 base ref 缩小检查；无法解析时安全回退到完整 `local-fast` |
| `... --full` | `local-fast` + 主应用/读卡 Feature Kotlin 编译 + 完整 Android 模块 Debug 单测及 Model/Domain JVM 单测 |
| `... --release` | `--full` + `run_quality_gate.sh` 质量快照 |

`local-fast` 当前包含：

- `verify_validation_app_isolation.sh`
- `check_new_files_guard.sh`
- `verify_architecture_boundaries.sh`
- `verify_module_dependency_whitelist.sh`
- `verify_module_api_visibility.sh`

`--full` 与 CI 共用 `run_jvm_tests.sh`：执行无模块前缀的 `testDebugUnitTest` 及 `:core:model:test :core:domain:test`。没有测试源码的模块可能显示 NO-SOURCE；Gradle 缓存命中不等于重新执行测试。

`--changed-only` 按 `BASE_REF`、`origin/$GITHUB_BASE_REF`、`origin/master`、`origin/main` 的顺序寻找强基线。找不到时不会相信局部 diff，而是扩大扫描，避免 false green。

### 质量快照

`run_quality_gate.sh` 调用 `collect_quality_snapshot.sh`，需要 `jq`。Lint 报告缺失时默认先运行 `:app:lintDebug`，结果写入 `build/quality-snapshot/`。

质量快照包含厂商 SDK 风险检查。经用户于 2026-09-19 明确确认，当前 QLZ 1.3.0.5 和腾讯人脸 6.6.2 已知事项改为警告；缺失报告或未接受的目标厂商问题仍失败，其他 Lint/签名检查不变。

本地读卡业务隔离守卫由本地 preflight 与 Android CI/Release 执行，也可单独运行：

```bash
bash scripts/quality/verify_validation_app_isolation.sh .
```

## Android CI

所有远端 Action 使用当前稳定主版本标签。共享构建环境使用 `actions/setup-java@v6`、`gradle/actions/setup-gradle@v6` 和 `android-actions/setup-android@v4`，JDK 仍为 Temurin 21。

[`setup-gradle` v6 发布说明](https://github.com/gradle/actions/releases/tag/v6.0.0)指出，其启用缓存时使用的 `gradle-actions-caching` 组件适用单独的使用条款，且移除了原有的跨运行配置缓存支持。当前未配置配置缓存专用输入，Gradle 自身的本地配置缓存设置不变。

代码/构建改动执行完整 JVM 业务测试、App Debug 构建、App/读卡 Lint 和质量守卫；不再使用固定 App 测试类过滤、伪模块影响列表或 full/partial 构建分支。

1. `select-checks` 始终验证文档，并由 `select_ci_smoke.sh` 选择是否需要构建和设备冒烟；仅文档变更不启动 Gradle/模拟器。文档保留 SDK、Gradle 和依赖版本检查，不复制或校验应用版本号。
2. `verify-build` 调用 `run_ci_checks.sh` 和 `run_jvm_tests.sh`，上传主应用 Debug APK 和所有模块测试报告，不常规构建 Debug AAB。
3. `instrumentation-smoke` 在前置构建成功且所选路径需要时执行。API 36 模拟器以真实启动用例为基础，按导航、WebView、服务、销售 UI 等路径追加离线用例；服务/定位及倒计时改动覆盖通知、精确闹钟、全屏提醒的授权回调链，以及首次读取期间 Home/锁屏后的排程与显示暂停；机型后台设置与共享引导改动追加关闭/确认分离、重建恢复、大字体操作可见、显式复查及设置返回刷新测试；共享定位申请验证拒绝不劝导及定位与通知分开。不自动运行需账号/硬件的 opt-in 测试。
   定位采集与诊断改动还选择高德 SDK 边界回归：离线注入错误 4 与成功回调，检查同客户端恢复、停止后的迟到回调隔离、30 秒网络超时与动作间隔切换，以及无后台采集时 `Main.immediate` 动作经真实 Handler 回调完成和释放临时客户端；使用真实 SDK 值类型，不调用真实定位服务器或护理接口。
   NFC 入口、事件总线及刷卡页面改动选择 `NfcIntentLifecycleDeviceTest`，以合成 Tag、私有事件总线和真实 Activity 生命周期验证启动消费、`singleTop` 新 Intent、重建不重放及同卡再次刷卡，不提交护理接口。
   销售界面、登录与协议、照片预览、首页与个人页布局、护理日期、服务完成返回及 WebView 关闭与渲染进程退出按相关源码和测试路径选测。数据库、迁移或 schema 改动选中 Core Data 的数据库生命周期和迁移测试，照片上传模块改动选中水印界面测试。两个库均按需构建并安装独立测试 APK，按类运行，避免触发需要外部编排的照片恢复测试。
4. 手动 CI、CI 核心脚本或构建配置改动、差异基线不可用时执行完整基础验证及全部离线冒烟集合，不将 HEAD 自身比较为空视为无需验证。CI 逐类核对 AndroidJUnitRunner 报告的总数、不同方法的成功状态及最终摘要，忽略、假设不成立、零用例或结果不完整均阻断。
5. PR 并发组跨提交稳定，新提交只取消同 PR 旧运行；主分支 Push 不自动取消。CI 本身仅有读取权限，无缓存删除 job。

`enable_kvm.sh` 被 CI 和独立 Baseline 工作流共用：等待 udev 权限事件完成，再确认 KVM 存在且可读写，缺失/超时/权限不足均阻断。Mac 本地模拟器不使用 Linux KVM；本地成功不替代 Actions 的 Linux 验收。

完整 JVM 集合仍不等于全部硬件或真实业务旅程验收。完整 connected tests 可由 `run_connected_android_tests.sh` 在指定设备执行。测试报告区分执行、缓存、跳过和未执行。

订单照片跨进程回归使用独立的 Core Data 测试包和本机 HTTP 服务。在专用模拟器上安装 `:core:data:assembleDebugAndroidTest` 的产物后，运行 `python3 scripts/quality/verify_photo_process_recovery.py --device emulator-5554 --output build/photo-process-recovery`（替换为实际模拟器序列号）。脚本终止测试包进程，再从新进程验证 JPEG 恢复、待补拍、原图保留和两个业务端点的实际 POST 次数。该测试只使用本地测试订单。

机型设置往返可单独执行 `DeviceCompatibilitySettingsNavigationTest`：从真实弹窗打开系统设置，通过系统返回验证刷新，不修改开关；不支持的厂商项会跳过。`ServiceCountdownRealSettingsTest` 仅供 API 34+ 模拟器显式验证，须传 `-e runRealSettings true` 并逐方法执行，预先满足实际定位、通知及提醒渠道条件，分别准备精确闹钟或全屏提醒缺失状态。外部执行器必须先备份 package/UID app-op，并在 finally 中恢复；精确闹钟撤权可能结束应用进程，不能在尚未退出的 instrumentation 内恢复。普通 CI 不运行该设置页测试。

`ServiceCountdownBackgroundInitializationTest` 在服务、倒计时、闹钟页面、定位相关改动及全量设备冒烟时运行。选中时，`instrumentation-alarms` 使用独立的 API 36 模拟器与 `instrumentation-smoke` 并行执行，避免复用其他测试的锁屏、通知和应用状态。只有闹钟作业设置 `SMOKE_RUN_REAL_ALARMS=true` 并授予通知、精确闹钟和全屏提醒权限。两个作业分别上传 `instrumentation-alarms-reports` 和 `instrumentation-smoke-reports`，任一失败均阻断 CI。

真实闹钟测试使用临时离线会话，不调用登录或护理接口。退到桌面和锁屏两个场景均须实际响铃，约 30 秒后自动停声并保留可操作通知。锁屏时还须自动打开原订单的提醒页。执行器分别核验两个场景的 `automatic_timeout_verified` 状态，跳过或缺少任一场景均阻断 CI。

本地默认只检查首次排程与生命周期。单独验证真实闹钟时，向 instrumentation 传 `-e runRealAlarm true`，空白设备还需 `-e initializeEmptyDevice true`。测试拒绝覆盖现有排程、提醒或定位恢复记录，需要可用的提醒权限和非静音闹钟音量。安全锁屏恢复时可能需人工解锁。CI 的自动授权仅用于专用模拟器，不能代替厂商真机的外放及锁屏验收。

工作流守卫执行 `test_*.py`：覆盖选择器、KVM、PR 并发、门禁调用、签名/产物、版本推送时机及存储保护。测试通过本地 Git 与工具替身执行，不发布版本或删除远端数据；步骤标题和固定时长不再作为主要约束。

当前 ci-required guards：

| 守卫 | 保护内容 |
|---|---|
| `verify_no_tracked_keystore_files.sh` | 禁止 keystore 进入 Git |
| `verify_ci_workflow_quality.sh` | 必要权限、版本完整性、触发、验证和发布行为契约 |
| `verify_validation_app_isolation.sh` | 检测只读本地、无旧助手模块或外部检测组件、主应用身份与共享实现 |
| `verify_lint_ignore_policy.sh` | 禁止不受控 Lint ignore |
| `verify_jetpack_compat_apis.sh` | 受保护 Jetpack API 使用 |
| `verify_baselineprofile_journeys.sh` | Baseline Profile 旅程存在且无 TODO |
| `verify_cancellation_guards.sh` | 敏感协程取消处理 |
| `verify_no_empty_catch_blocks.sh` | 禁止空 catch |
| `verify_target_sdk_upgrade.sh` | targetSdk 与 workflow smoke 约束同步 |
| `verify_exact_alarm_permission_config.sh` | 精确闹钟 Manifest 策略 |
| `verify_architecture_boundaries.sh` | 分层、legacy freeze、ViewModel 和代码规模规则 |
| `verify_module_dependency_whitelist.sh` | Gradle 项目模块依赖边 |
| `verify_module_api_visibility.sh` | 跨模块公共 API 边界 |
| `verify_lint_warning_allowlist.sh` | Lint 报告新增 warning 和 waiver 漂移 |

## Android Release

唯一入口为分支上的 `workflow_dispatch`，无发布模式、Tag Push、临时依赖切换或生成 Baseline 选项。依赖来源由版本化构建配置管理；Baseline 使用独立工作流。

- 按准确源 SHA/分支确认 Android CI 成功且 `verify-build` 真正通过；文档专用绿色结果不能充当构建证据，需手动 CI。
- 不重建无消费的 Debug APK；保留必要的 Lint 与厂商风险检查，常规静态门禁由同源提交 CI 提供。
- 要求真实 Release 签名；`assembleRelease / bundleRelease` 仍依赖 `verifyReleaseConfiguration`，R8/资源压缩及导出组件检查不变。
- 本地仅在 `constants.gradle.kts` 递增版本，不修改技术栈文档；正式 APK/AAB、签名、身份、版本、不可调试属性、mapping 及校验和全部通过后，才提交并推送版本，版本提交仅允许修改该构建常量文件。
- 发布使用稳定并发组且不自动取消进行中的发布；分支已前进或标签存在时拒绝强推/覆盖，发布失败保留诊断，不自动改写远端历史。
- 标签为 `v<versionName>-<versionCode>`，正式、非草稿、非预发布，设为 Latest；APK/AAB 保留版本、日期、版本号和 release 标识。
- 主应用 APK/AAB、SHA-256 校验和及 mapping ZIP 进入 GitHub Release；Actions 同时留存验证产物。历史版本不修改，不构建独立助手。

`test_release_workflow.py` 和 `test_release_sequence.py` 覆盖产物命名、签名/身份失败、源 CI、版本只在本地准备、远端分支前进、已存在标签和推送时序。`test_release_policy.py` 保护既有厂商风险接受范围；不使用签名/Lint 豁免制造绿色。

用户已明确接受以下当前风险，Release 输出警告而不因此单独失败；这不是问题已修复或全设备兼容的保证：

- QLZ 已使用默认正式环境和用户确认的现有 appKey，旧测试模式告警输入已删除；这不消除以下厂商风险。
- QLZ 1.3.0.5 可达代码存在弱 TLS trust manager。
- 当前腾讯人脸 ARM64 native library 不满足 16 KB 对齐。
- 人脸 AAR 的 consumer rules 含已知全局选项。

详见 [QLZ SDK 接入](../integrations/qlz-sdk.md)。

## 其他 workflows

| Workflow | 作用 |
|---|---|
| `Baseline Profile` | 独立手动/定时生成并校验 Baseline Profile |
| `Face SDK Migration Check` | 验证本地 AAR 与私有 Maven 来源切换后的 compile/lint/manifest/assemble |
| `CI Health Monitor` | 收集运行健康指标并按阈值报告 |
| `Actions Runs Cleanup` | 唯一存储维护入口，清理过期 run/artifact/cache |

`Face SDK Migration Check` 仅相关接入文件变化或手动运行时执行切源构建检查；普通业务单测由 Android CI 负责。

存储维护不影响已完成构建的结果。近期创建或访问的缓存受到保护；报告和运行记录至少保留 7 天，运行保留期不能短于 artifact 保留期。容量超标优先删除到期对象，仍超限只告警，不提前删除保护期内对象；GitHub Release 不在清理范围内。

## Release-only 关键门禁

| 门禁 | 事实来源 | 常见修复方向 |
|---|---|---|
| Release exported components | `verify_release_exported_components.sh` | 收紧 Manifest 或有依据地更新 allowlist |
| Vendor SDK risk policy | `verify_vendor_sdk_release_readiness.sh` | 当前已接受事项告警；其他目标厂商问题仍需处理 |
| Release config | `verify_release_config.sh` | 错误参数阻断，仅已接受的厂商风险告警 |
| Signing safety | build-logic + Release workflow | 配置真实 keystore，不使用 debug 签名 |
| Baseline profile source | Release workflow | 生成/提交受支持的 profile 或明确 warning |

## Lint waiver 规则

`verify_lint_warning_allowlist.sh` 默认 `LINT_ENFORCE_UNUSED_WAIVERS=auto`：

- 本地：未使用 waiver 作为阻断，推动及时清理。
- GitHub Actions：未使用 waiver 默认仅提示，降低环境差异导致的 post-merge 噪声。
- CI 仍可通过 `LINT_ENFORCE_UNUSED_WAIVERS=true` 强制严格模式。
- 版本目录产生的 `GradleDependency` 与 `NewerVersionAvailable` 仅作为 advisory 输出，不阻断 CI；依赖升级由每周 Dependabot PR 承载，并单独执行兼容性回归。
- `AndroidGradlePluginVersion` 仅在 Wrapper 提示 Gradle 新版本，或版本目录提示 `com.android.application`、`com.android.library`、`com.android.test`、`com.android.tools.build:gradle` 新版本时作为 advisory，均须为 `A newer version … is available` 消息。兼容性要求、其他来源和新 warning 仍阻断。Gradle/AGP 升级通过独立 PR 验证。

新增 warning 应优先修复根因。只有有 Owner、范围和退出条件的已知厂商问题才可进入 waiver；未经明确接受的发布阻断问题不能靠新增 waiver 绕过。

2026-12-12 对照主分支和 PR #176、#179 的 Lint 报告复核了两项豁免，按原范围续期 30 天，下一次复核期限为 `2027-01-11`。

- `Aligned16KB` 涉及 Bugly `4.1.9.7` 的 x86_64 原生库。腾讯人脸的既有豁免限于 `6.6.2-8e4718fc`。
- `TrustAllX509TrustManager` 涉及 `qcloud-foundation:1.5.82` 的既有分支及 QLZ `1.3.0.5` 的 TLS 证书校验风险。

上述风险仍存在。新版本、新来源、其他阻断告警及豁免到期均会阻断 CI。厂商替换版本通过 Lint 和 SDK 回归后移除相应例外。

## 生成报告的位置

- 质量快照：`build/quality-snapshot/`
- 构建基线：`build/reports/baseline/build-baseline.md`
- Lint：`app/build/reports/`
- 单测：各模块 `build/reports/tests/` 和 `build/test-results/`
- CI 运行指标：调用脚本指定的 `build/` 输出目录或 CI artifact

上述机器生成报告是一次性证据，不提交到 `docs/`。长期已知限制维护在[工程风险](../analysis/project-review.md)，不保存构建输出或会话日志。

## 推荐命令

```bash
# 文档/轻量架构改动
bash scripts/quality/preflight_local.sh --local-fast

# Kotlin/业务改动
bash scripts/quality/preflight_local.sh --full

# 完整 App 与 core:data connected tests
ANDROID_SERIAL=emulator-5554 bash scripts/quality/run_connected_android_tests.sh --continue

# 与 CI 相同的 JVM、Lint、Debug 构建入口
bash scripts/quality/verify_validation_app_isolation.sh .
bash scripts/quality/run_jvm_tests.sh :app:lintDebug :feature:carddiagnostics:lintDebug :app:assembleDebug
bash scripts/lint/verify_lint_warning_allowlist.sh app/build/reports/lint-results-debug.txt

# 查看完整 release-oriented 快照，已接受厂商风险仍输出警告
bash scripts/quality/preflight_local.sh --release
```

只运行与改动风险相称的最小集合，但不能用“普通 CI 不跑测试”作为跳过相关单元测试或真机回归的理由。

## 读卡检测验收

自动化覆盖读卡解析、大 Logo 长按/短按与无震动、取消/生命周期与 Navigation 3 返回，正式包构建与 R8 检查不替代真机流程。

修改读卡功能时，按影响范围验证登录页长按确认、取消/返回、前后台及 NFC/R65C 读取与资源释放；检测无须登录，不提交业务数据。当前长按入口和实际读卡已由用户确认通过，不再保留旧硬件待验收项。
