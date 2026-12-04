# Noxfold-Sync 现代化与冗余排查报告

日期：2026-12-03
范围：`app/`（Kotlin + Compose 主工程）、构建配置、Manifest、资源与 CI；不含 `syncthing/` 子模块内的 Go 源码。
性质：初版为只读排查；P1/P2 修复已于同日实施，结果见第 9 节。文中行号均指修复前的状态。

## 1. 结论摘要

**整体现代化程度很高，不存在大版本落后。** 工具链为 AGP 9.3.2 / Gradle 9.7.1 / Kotlin 2.4.10 / compileSdk 37 / targetSdk 36 / Java 21；UI 为 Compose Material3 + Navigation 3，服务层为协程 + Flow + OkHttp，模型使用 kotlinx.serialization。主工程与单元测试共 204 个 Kotlin 文件（`app/src/main` 169 个、`app/src/test` 35 个）中没有 AsyncTask、RxJava、LiveData、EventBus、LocalBroadcastManager、`startActivityForResult` 或实际使用的 `GlobalScope`。仓库中仅有的 2 个 Java 文件与 1 个 XML 布局都在 `scripts/debug/SyncthingReceiverTestApp` 调试夹具里，不属于发布 APK。

剩余问题集中在四类：

1. **少量用户可见/功能/安全风险（P1）**：`locales_config.xml` 的非法 BCP-47 标签、媒体库删除使用废弃 `DATA` 列、WebView 的隐藏 API 反射、导出组件面过宽、拍照功能过度要求全盘存储权限。
2. **冗余与死代码（P2，本轮重点关注）**：整条 WebView 路由链路不可达、未使用的导航 helper、重复工具函数、失效的 `lint.xml` 路径、Manifest 死属性、minSdk 26 下不可达的 PNG 图标、少量过时 API。
3. **依赖与构建卫生（P2）**：`material-icons-extended` 冻结、Accompanist 单点依赖、zxing 旧栈与过时注释、alpha 依赖、若干 Gradle 配置冗余。
4. **架构与工程（P3，可选）**：无 ViewModel、多 Activity + 双 NavDisplay 样板、SharedPreferences 混合期、无仪器测试/截图测试、无代码风格工具。

现有 lint 报告（`app/build/reports/lint-results-debug.txt`）为 **0 errors / 322 warnings / 7 hints**。Warning 中 259 条是翻译卫生问题，42 条是可用的 KTX 改写建议，真正的结构性问题很少。

## 2. 排查方法与基线

### 2.1 排查手段

- 阅读构建脚本、版本目录、Gradle/CI 配置与 `AndroidManifest.xml`。
- 全仓检索 Kotlin/XML 源码中的旧 API 与模式，并对"不可达"结论做全仓（含 `app/src/test`）调用者检索。
- 使用现有 lint 文本报告 `app/build/reports/lint-results-debug.txt` 作为交叉验证；报告由本仓库的一次 debug 构建生成，引用行号已按当前源码复核。
- 检查合并后 Manifest（`app/build/intermediates/merged_manifest/release/...`），区分"写了但被忽略"与"真正进入 APK"的属性。
- 对疑似无效的 Manifest 属性，直接查阅 `$ANDROID_HOME/platforms/android-37.2/data/res/values/attrs_manifest.xml` 与依赖 AAR 的 Manifest 验证（见第 6 节）。

### 2.2 版本基线

| 项目 | 当前值 | 位置 |
|---|---|---|
| AGP | 9.3.2 | `gradle/libs.versions.toml:21` |
| Gradle | 9.7.1 | `gradle/wrapper/gradle-wrapper.properties:4` |
| Kotlin | 2.4.10 | `gradle/libs.versions.toml:36` |
| compileSdk / targetSdk / minSdk | 37 / 36 / 26 | `gradle/libs.versions.toml:4,7,5` |
| NDK | 29.0.14206865 | `gradle/libs.versions.toml:6` |
| Java / JVM target | 21 | `app/build.gradle.kts:142-151` |
| Compose UI / Material3 | 1.11.3 / 1.4.0 | `gradle/libs.versions.toml:25,22` |
| Navigation3 | 1.1.3 | `gradle/libs.versions.toml:42` |
| 代码构成 | 204 Kotlin（main 169 + test 35）；2 Java + 1 XML layout 均在调试夹具 | `app/src/main`、`app/src/test`、`scripts/debug/` |

### 2.3 已经达标、无需改动的现代实践

- Compose-only UI：`app/src/main/res` 下无 `layout/` 目录；无 AppCompat、无 Material2 composable。
- Navigation 3 + Material3 Adaptive，含列表-详情双栏与预测性返回动画（`ui/nav/AppNavDisplay.kt`）。
- 全部 Activity 调用 `enableEdgeToEdge()`；`android:enableOnBackInvokedCallback="true"`。
- Material You 动态取色（`ui/theme/ApplicationTheme.kt:122-133`）、AMOLED 主题、自适应图标与 monochrome 层。
- 前台服务类型化：`foregroundServiceType="specialUse"`（`AndroidManifest.xml:203`）与 `startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`。
- 网络层 OkHttp + 自定义 TrustManager；模型 kotlinx.serialization；手动 DI 已替代 Dagger。
- Release 开启 R8、资源压缩、native 符号剥离；CI action 固定 commit SHA 且使用 Java 21；Gradle wrapper 带 SHA-256 校验；Dependabot 已配置。
- 单元测试 35 个文件、266 个 `@Test`，含 Robolectric 与 2 个 Compose UI 测试。

## 3. P1 — 用户可见 / 功能 / 安全风险

### 3.1 `locales_config.xml` 使用资源限定符而非 BCP-47 标签

位置：`app/src/main/res/xml/locales_config.xml:8,16,31,40,41`（另有 `:21,23`、`:3`）。

- `ca-rES`、`es-rMX`、`pt-rBR`、`zh-rCN`、`zh-rTW` 是**资源目录限定符**格式，不是 `locale-config` 要求的 BCP-47 标签。`rXX` 不是合法子标签，解析器会截断或误读；实际后果是 Android 13+ 的"每应用语言"列表出现歧义，至少 `zh-CN` 与 `zh-TW` 无法区分。
- `:21` 的 `in` 与 `:23` 的 `iw` 是印尼语/希伯来语的旧代码，现代 BCP-47 为 `id`/`he`。
- `:3` 声明了 `en-GB`，但不存在 `values-en-rGB`，英文实际走默认资源，该条目只会产生一个与 English 行为相同的重复选项。

建议：改为 `ca-ES`、`es-MX`、`pt-BR`、`zh-CN`、`zh-TW`、`id`、`he`；删除 `en-GB` 或补充对应资源。资源目录本身（`values-ca-rES` 等）可以保留，Android 仍支持该限定符格式。

### 3.2 媒体库删除依赖废弃的 `DATA` 列

位置：`app/src/main/java/com/nutomic/syncthingandroid/service/EventPoller.kt:403-410`。

使用 `MediaStore.Images.ImageColumns.DATA` 作为 `ContentResolver.delete()` 的 selection。`DATA` 自 Android 10（API 29）起废弃，在 scoped storage 与 targetSdk 36 下可能静默失败，导致 Syncthing 删除的文件仍留在系统相册。

建议：先按 `_id`/`DISPLAY_NAME` 查询 MediaStore，再按 content URI 删除；或使用 `MediaScannerConnection.scanFile` 触发扫描。修改后需在 Android 11+ 真机验证相册记录同步消失。

### 3.3 WebView 的隐藏 API 反射与过时兼容代码

位置：`app/src/main/java/com/nutomic/syncthingandroid/activities/WebGuiActivity.kt`。

- `:386-429`：通过反射读取 `android.app.LoadedApk.mLoadedApk`、遍历私有 `mReceivers`、构造 `ProxyChangeListener` 调用，以清空 WebView 代理。lint 报 3 条 `DiscouragedPrivateApi`；在新 Android 版本的非 SDK 接口限制下不可靠，且注释中的示例仍停留在 KitKat 时代。
- `:89-93`：保留已废弃的 `shouldOverrideUrlLoading(WebView, String)` 重载，并在注释中称 "minSdk is 23"；项目 minSdk 已是 26，该重载不再需要。
- `:354-359`：反射 `SslCertificate.mX509Certificate`。公共方法 `SslCertificate.getX509Certificate()` 自 API 29 起可用（已在平台 `api-versions.xml` 核实），可在 API 29+ 走公共 API，仅 26–28 保留反射。

建议：代理需求改用 `androidx.webkit` 的代理覆盖 API（API 29+，需新增依赖）；删除废弃重载与过时注释；证书读取按 SDK 分层。

### 3.4 导出组件面过宽

位置：`app/src/main/AndroidManifest.xml`。

| 组件 | 现状 | 风险 |
|---|---|---|
| `PhotoShootActivity`（`:87-91`） | `exported="true"`，无 intent-filter | 任意应用可显式拉起相机拍摄流程；QS 磁贴为同应用启动，不需要导出 |
| `LogActivity`（`:153-160`） | `exported="true"` + 自定义 action，无权限保护 | 任意应用可打开日志页 |
| `AppConfigReceiver`（`:219-227`） | `exported="true"`，START/STOP/FOLLOW | 设置开启"通过广播控制服务"后，任意应用可启停同步；建议加 signature 权限或改用显式组件 |

建议：PhotoShootActivity 直接设 `exported="false"`；LogActivity 与 AppConfigReceiver 先确认是否存在外部自动化用途（wiki 中有相关说明），再收敛导出面或加签名级权限。

### 3.5 拍照功能过度要求全盘存储权限

位置：`activities/PhotoShootActivity.kt:58-63`、`ui/screens/photoshoot/PhotoShootIntroScreen.kt:46,112-114`。

照片写入的是应用专属目录 `/storage/emulated/0/Android/media/<pkg>/Pictures`（`util/FileUtils.kt:218`），并不需要 `MANAGE_EXTERNAL_STORAGE`。当前逻辑在 Android 11+ 上仍要求 `Environment.isExternalStorageManager()`，会劝退只想用拍照同步的用户。

建议：确认 API 26–28 上该路径是否需要 `WRITE_EXTERNAL_STORAGE`；在 API 29+ 去掉全盘权限前置，仅保留相机权限。此项涉及权限模型与产品行为，改动前建议真机验证。

## 4. P2 — 冗余与死代码

### 4.1 已确认不可达的代码

以下均已在全仓（含 `app/src/test`）检索确认无调用者。

| 链路 | 涉及位置 | 处理建议 |
|---|---|---|
| WebView 路由 | `ui/nav/AppRoute.kt:51`、`ui/nav/AppNavigator.kt:32`、`ui/nav/IntentAppNavigator.kt:30`、`activities/MainActivity.kt:241-243`、`ui/ActivityHost.kt:95-99`、`activities/WebViewActivity.kt`、`ui/screens/webview/WebViewScreen.kt`、`AndroidManifest.xml:131` | 整条链路删除；当前没有任何代码推入 `AppRoute.WebView`，`WebViewActivity` 也无外部入口 |
| Log 路由 | `ui/nav/AppRoute.kt:48`、`IntentAppNavigator.kt:28`、`MainActivity.kt:238-240`、`ActivityHost.kt:94` | 删除 Nav3 路由与入口；**保留** `LogActivity`/`LogScreen`，它们仍被 `NotificationHandler`、设置页与 onboarding 通过直接 Intent 使用 |
| 未使用的导航 helper | `AppNavigator.kt:29,31,32`（`openSyncConditions`/`openLog`/`openWebView`） | 删除；界面实际直接调用 `navigateTo(AppRoute.SyncConditions(...))`（`FolderEditScreen.kt:404`、`DeviceEditScreen.kt:374`） |

### 4.2 构建 / Manifest / 资源清理（用户重点关注）

#### 4.2.1 Manifest

| 位置 | 问题 | 建议 |
|---|---|---|
| `:117,127,162,182,189,198` | `android.support.PARENT_ACTIVITY` meta-data 与 `parentActivityName` 重复，支持库时代遗留 | 删除 meta-data，保留 `parentActivityName` |
| `:169,176` | `android.support.UI_OPTIONS="splitActionBarWhenNarrow"` 自 API 21 起已无效果 | 删除 |
| `:258,269,280` | QS tile 服务的 `tools:targetApi="24"`，minSdk 26，lint 报 `ObsoleteSdkInt` | 删除 |
| `:11` | `uses-sdk tools:overrideLibrary="com.google.zxing.client.android"`；zxing AAR 的 minSdk 为 19（已查 transform 后的 Manifest），低于 26 | 删除 |
| `:55` | `fullBackupContent="false"` 在 `allowBackup="false"` 下冗余（`dataExtractionRules` 已覆盖新系统） | 删除，改由 `dataExtractionRules` 统一表达 |
| `:64,66` | `hardwareAccelerated="true"` 自 API 14 起就是默认值；`installLocation="internalOnly"` 是"禁止移到 SD 卡"的显式策略，不是默认值 | 删除 `hardwareAccelerated`；`installLocation` 如确为产品策略则保留并加注释 |
| `:13` | `WRITE_EXTERNAL_STORAGE` 未声明 `android:maxSdkVersion="29"`；代码在 API < 30 才请求（`PermissionUtil.kt:26-44`） | 加 `maxSdkVersion="29"`，不要直接删 |
| `:67-68` | `requestLegacyExternalStorage`/`preserveLegacyExternalStorage` 在 targetSdk 36 上基本失效，仅对历史安装升级有残余意义 | 明确升级迁移策略后删除；若仍需兼容旧版升级，保留并加注释说明 |

补充：`uses-permission android:minSdkVersion="37"`（`:38-41`）**不是**错误属性，见第 6 节；`android.support.FILE_PROVIDER_PATHS`（`:248`）是 FileProvider 的固定 meta-data 名，必须保留。

#### 4.2.2 资源

| 位置 | 问题 | 建议 |
|---|---|---|
| `values/strings.xml:156` 及 38 个 locale | `suggest_file_manager_app_dialog_text` 零引用；运行时代码只使用 `suggest_file_manager_app_dialog_title` | 删除该字符串的所有翻译 |
| 7 个 `translatable="false"` 字符串：`wiki_url`、`syncthing_forum_url`、`socks_proxy_address_example`、`privacy_policy_url`、`preference_app_theme_amoled`、`issue_tracker_url`、`http_proxy_address_example` | 38 个翻译目录仍有条目；lint 每个键报 37 条 `Untranslatable`（合计 259 条），构建时会忽略这些翻译 | 从翻译文件删除，或确认需要翻译则去掉 `translatable="false"` |
| `values-sr/strings.xml:817`、`values-be/strings.xml:846` | 复数 `one` 不含数字占位符（`ImpliedQuantity`） | 补充 `%d` 或改为非 plurals 字符串 |
| `mipmap-anydpi-v26/`（main 与 debug） | minSdk 26，lint 报目录限定符多余 | 重命名为 `mipmap-anydpi/` |
| `mipmap-*/ic_launcher.png`、`mipmap-*/ic_launcher_photoshoot.png`、`drawable-ldpi/ic_launcher_photoshoot.png`（main 与 debug 各一套） | 自适应图标在 API 26+ 恒优先，这些密度回退不可达 | 删除这些 PNG。**不要删** `ic_launcher_photoshoot_foreground.png`、`mipmap/ic_background.png`、`mipmap/ic_foreground.png`，它们仍被自适应图标 XML 引用 |
| `mipmap-anydpi-v26/ic_launcher_photoshoot.xml` | 缺少 `<monochrome>`，Android 13+ 主题图标与主图标表现不一致 | 补 monochrome 层 |
| `drawable-*/ic_stat_notify.png` | 4 份位图通知小图标 | 可替换为单个 vector，减少体积与维护面 |

#### 4.2.3 `lint.xml`

位置：`app/lint.xml`。

- `:75-99` 指向已删除的 `layout/widget_toolbar.xml`、`activity_first_start.xml`、`activity_photo_shoot_intro.xml`、`fragment_*_versioning.xml`；`:104` 指向已不存在的 `WebViewActivity.java`。
- `:87-93` 全局 `severity="ignore"` 了 `UnusedResources`，导致上面那些不可达 PNG 与字符串一直没被发现。
- `:78` 关闭 `OldTargetApi`、`:81` 关闭 `PrivateResource` 属于历史策略，可一并复核。

建议：删除失效路径；把 `UnusedResources` 恢复为 warning（或至少只 ignore 确有需要的路径），先把现有死资源清完再开启，避免一次性刷屏。

#### 4.2.4 构建配置与 Gradle

| 位置 | 问题 | 建议 |
|---|---|---|
| `gradle.properties:2` | `android.nonTransitiveRClass=false`，与现代默认相反 | 改为 `true` 并全量编译验证 |
| 根 `build.gradle.kts:10-16` | 所有插件均通过 `plugins { alias(...) }` 引入，`buildscript.repositories` 已冗余 | 删除 |
| `settings.gradle.kts:17` | `jitpack.io` 仓库；当前声明的依赖均在 Google Maven / Maven Central | 试删后用 `./gradlew dependencies` 与完整构建验证；若某个传递依赖确需 jitpack，应加注释说明 |
| `app/build.gradle.kts:45` | 硬编码 `androidx.test:monitor:1.8.0`，lint 报 `UseTomlInstead` | 移入 `libs.versions.toml` |
| `app/build.gradle.kts:79-113` | 两段 `signingConfigs.create` 重复复制 `local.properties` 解析逻辑 | 抽成一个局部函数/扩展后复用 |
| `app/build.gradle.kts:183-186` | `lint { targetSdk = ... }` 与 `defaultConfig.targetSdk` 重复 | 删除 lint 块中的重复声明 |
| `app/build.gradle.kts:165-173` | splits 通过 `gradle.startParameter.taskNames` 字符串匹配决定是否启用，依赖调用方式，较脆弱 | 可改用属性/构建变体开关；不改也能工作 |
| `app/build.gradle.kts:175-181` | `jniLibs.useLegacyPackaging = true` | **保留**，见第 6 节 |

### 4.3 代码重复

| 重复项 | 位置 | 建议 |
|---|---|---|
| `shellQuote` 两份，逻辑逐字相同 | `util/Util.kt:505`、`ui/screens/folderpicker/FolderPickerScreen.kt:71` | 统一到 `Util` |
| `OnResultListener1<T>` 定义三份 | `util/ConfigRouter.kt:23-25`、`service/RestApi.kt:125-127`、`util/ConfigXml.kt:69-71` | 保留一份（建议 `RestApi` 或独立文件），其余引用同一类型 |
| `logV` 私有实现八份 | `ConfigBackupManager.kt:446`、`QuickSettingsTileSchedule.kt:144`、`ReceiverManager.kt:56`、`EventPoller.kt:480`、`RunConditionMonitor.kt:934`、`SyncthingRunnable.kt:479`、`RemoteCompletion.kt:249`、`LocalCompletion.kt:188` | 抽一个共享 verbose logger |
| Activity 宿主样板（`setContent { ApplicationTheme { CompositionLocalsHost { ... } } }`） | 13 个 Activity | 可下沉为统一宿主函数；优先级低 |

### 4.4 minSdk 26 下已无意义的兼容代码

| 位置 | 问题 |
|---|---|
| `receiver/BootReceiver.kt:40-44` | `SDK_INT >= O` 恒真，`else startService(...)` 永远不可达（lint `ObsoleteSdkInt`），可直接简化为 `startForegroundService` |
| `activities/WebGuiActivity.kt:89-93` | 注释称 minSdk 23、保留废弃的 `shouldOverrideUrlLoading(String)` |
| `activities/RecentChangesActivity.kt:343-350` | 注释称 `merge`/`putIfAbsent` 需要 API 24、minSdk 23，因而手写 `keepHighest`；minSdk 已是 26，可直接使用标准 Map API |
| `service/RunConditionMonitor.kt:816` | 注释 "Never called on API 23" 已过时 |

### 4.5 过时 API（功能可用，但属于技术债）

| 位置 | 问题 | 现代写法 |
|---|---|---|
| `activities/ShareActivity.kt:32-33,42-43` | `Intent.getParcelableExtra(String)` / `getParcelableArrayListExtra(String)` 自 API 33 废弃 | `IntentCompat.getParcelableExtra(...)` / `getParcelableArrayListExtra(...)`（core-ktx） |
| `service/SafObservers.kt:85-86` | `FileObserver(String path, int mask)` 废弃 | `FileObserver(File directory, int mask)` |
| `service/RunConditionMonitor.kt:911`、`ui/screens/settings/SettingsRunConditionsScreen.kt:457` | `WifiManager.connectionInfo` 废弃 | 使用默认网络回调 + `NetworkCapabilities.transportInfo`（需结合定位权限策略验证） |
| `activities/PhotoShootActivity.kt:115` | `MediaStore.Images.Media.getBitmap()` 废弃，且仅用于读宽度 | `BitmapFactory.Options.inJustDecodeBounds` 或 `ImageDecoder` |
| `util/Util.kt:492-499` | `ActivityManager.getRunningServices()` 废弃，仅返回本进程的缓存快照 | 改为进程内 `ServiceConnection`/服务状态流 |
| `service/ReceiverManager.kt:20-24` | 对系统电池/省电广播统一使用 `RECEIVER_EXPORTED` | 改为 `RECEIVER_NOT_EXPORTED`（系统广播仍可接收），仅确需接收第三方广播时才导出 |
| 9 处 `context.startService(...)` | `HomeScreen.kt:607,617`、`SettingsTroubleShootingScreen.kt:168,195`、`SettingsRunConditionsScreen.kt:343`、`SettingsBehaviorScreen.kt:130`、`MainActivityDialogsHost.kt:78`、`SyncthingRunnable.kt:206,215`（另有 `BootReceiver.kt:43` 的死分支） | 统一改用 `ContextCompat.startForegroundService(...)`，避免后台启动限制的边界问题 |

补充：`getRunningServices` 的两个使用点 `QuickSettingsTileSchedule.kt:87`、`QuickSettingsTileForce.kt:18` 还存在逻辑耦合——磁贴在 `onStartListening` 中自行 `bindService(BIND_AUTO_CREATE)`，会创建服务，从而使"服务是否运行"的判断可能恒为 true。清理该 API 时应一并重做磁贴的可用性判断。

### 4.6 依赖老化点

| 依赖 | 现状 | 说明 |
|---|---|---|
| `material-icons-extended` | 1.7.8，其余 Compose 1.11.3 | 该 artifact 已冻结、不再随 Compose 发布；代码实际使用 71 个图标。可改为只引入所需 vector，或评估 Material Symbols 方案。release 经 R8 后体积影响有限，debug 构建影响更大 |
| Accompanist Permissions | 0.37.3 | Accompanist 处于维护/弃用状态；仅 `SettingsRunConditionsScreen.kt:46-48,333` 一处使用，可改 `rememberLauncherForActivityResult` 后移除依赖 |
| `zxing-android-embedded` / `zxing-core` | 4.3.0 / 3.3.0 | 4.3.0 为 2020 年版本；`libs.versions.toml:45-46` 的 "不升级 zxing:core 以兼容 Android 6.0" 注释已过时（minSdk 26）。短期可解锁 core 版本，长期可评估 CameraX + ML Kit 或其他扫码方案 |
| aboutLibraries | 14.0.0-a01 | alpha 版本用于生产构建，建议跟进稳定版 |
| OkHttp | 4.12.0 | 5.x 已是主版本；升级需回归 REST/TLS/代理路径，优先级中低 |

### 4.7 主题与冷启动

位置：`app/src/main/res/values/themes.xml:3`、`values-night/themes.xml:3`。

应用主题继承平台 `Theme.Material.Light.NoActionBar` / `Theme.Material.NoActionBar`，只跟随系统夜间模式；而 App 内可强制 Light/Dark/AMOLED（`ui/theme/ApplicationTheme.kt:101-136`）。当系统为亮色、用户强制暗色/AMOLED 时，冷启动窗口背景与首帧 M3 surface 不一致，可能闪白；也没有 SplashScreen API 适配。

建议：为 XML 主题补 `android:windowBackground`（或引入 `androidx.core:core-splashscreen` 并配置启动图标/背景），使冷启动背景与 Compose 主题策略一致。

## 5. P3 — 架构与工程建议（本轮不实施）

1. **状态管理**：全仓无 `ViewModel`/`SavedStateHandle`。编辑草稿靠自写 `EditStateStore` + `rememberSaveable`，Onboarding 用 Java `Serializable` 序列化整块 UI state（`OnboardingActivity.kt:53,224,232`），并在 Manifest 中用 `configChanges` 阻止重建。可逐步引入 ViewModel 统一状态与进程死亡恢复。
2. **多 Activity 结构**：`MainActivity` 与 `SettingsActivity` 各自维护一套 NavDisplay；Device/Folder/Picker/SyncConditions/Log 等 13 个 Activity 大多只是 `CompositionLocalsHost` 壳。可评估单 Activity + Navigation 3 deep link，减少导航、主题、服务绑定样板（改动大，需单独设计）。
3. **SharedPreferences 混合期**：`ui/screens/settings/SharedPreferenceFlow.kt:19-30` 自述处于 "hybrid phase"，需要在 Flow 与 SharedPreferences 之间双向同步；偏好存在 `PreferenceManager` shim、`AppPrefs`、`AppLocals.appPreferences()`、直接 `getDefaultSharedPreferences` 四类入口。长期可统一入口并迁移 DataStore。
4. **测试**：无 `androidTest`、无截图测试；只有 2 个 Compose UI 测试（`AdaptiveContentWidthTest`、`HomeGroupCardTest`）。APK 里的 `assets/dexopt/baseline.prof` 来自依赖库，没有应用自有 baseline profile。可考虑 Baseline Profile 模块与 Roborazzi/Paparazzi 截图测试。
5. **工具链**：无 ktlint/detekt/spotless、无 `.editorconfig`；lint 只作为 CI 一环且仅有 `abortOnError`。可引入 ktlint 或 detekt 并加入 CI。
6. **调试夹具**：`scripts/debug/SyncthingReceiverTestApp` 是独立旧工程（AGP 8.10 / Kotlin 2.1.20 / compileSdk 35 / Java 17 / AppCompat），也是全仓仅有的 Java 与 XML layout 来源。它不参与主构建，建议在 README/脚本中标注 debug-only，或升级其版本，避免被误认为主工程遗留。

## 6. 证伪与不建议改动项

排查中有几条初看像问题、经验证不应处理，记录在此避免后续无效修改：

1. **`uses-permission android:minSdkVersion="37"` 有效**（`AndroidManifest.xml:38-41`）。API 37 平台的 `attrs_manifest.xml` 中，`AndroidManifestUsesPermission` 已定义 `minSdkVersion` 属性；合并后的 Manifest 也原样保留。不要按旧文档当成非法属性删除。
2. **`ic_launcher_photoshoot_foreground.png`、`ic_background.png`、`ic_foreground.png` 不能删**。它们分别被 `mipmap-anydpi-v26/ic_launcher_photoshoot.xml` 与 `ic_launcher.xml` 引用；只有不带 `_foreground`/`_background` 的 `ic_launcher.png`、`ic_launcher_photoshoot.png` 密度回退不可达。
3. **`jniLibs.useLegacyPackaging = true` 是必要配置**（`app/build.gradle.kts:175-181`）。`SyncthingRunnable` 从 `nativeLibraryDir` 直接执行 `libsyncthingnative.so` 子进程（`SyncthingRunnable.kt:69,438-469`），依赖安装时解压，不能当作遗留打包选项删除。
4. **`LogActivity`/`LogScreen` 仍在使用**。只有 Nav3 的 `AppRoute.Log` 与 `openLog()` 链路不可达；日志页本身被通知、设置与 onboarding 直接启动，不能一起删。
5. **`android.support.FILE_PROVIDER_PATHS` 不是 support-library 遗留**（`AndroidManifest.xml:248`）。它是 FileProvider 读取路径配置的固定 meta-data 名称，保留。
6. **zxing `tools:overrideLibrary` 可以删，但 zxing 依赖本身不应急于删除**。扫码仍被设备添加/编辑流程使用，替换需要完整回归。
7. **`jitpack.io` 仓库不能删**。报告初稿根据静态依赖清单推测所有依赖都在 Google Maven / Maven Central；实际删除后构建报 `Could not find io.github.topjohnwu.libsu:core:6.0.0`，libsu 只通过 JitPack 发布。已恢复仓库并加注释。

## 7. 建议修复顺序

> 以下是实施前的排序清单；P1/P2 已于 2026-12-03 实施（见第 9 节），P3 仍待独立设计。

**第 1 批（P1，需真机验证）**

1. 修正 `locales_config.xml` 的 BCP-47 标签。
2. `EventPoller` 改为按 content URI 删除媒体库记录，验证相册状态同步。
3. 收敛 `PhotoShootActivity`/`LogActivity`/`AppConfigReceiver` 的导出面（先确认外部自动化契约）。
4. 去掉拍照功能在 API 29+ 的全盘存储权限前置（先验证 API 26–28 路径）。
5. WebView 代理改用 `androidx.webkit`；证书反射按 API 29 分层；删除废弃重载。

**第 2 批（P2，行为不变，可独立提交）**

6. 删除 WebView/Log 路由死链路与未使用导航 helper（保留 LogActivity）。
7. Manifest 清理：`android.support.*` meta-data、`tools:targetApi="24"`、`overrideLibrary`、冗余默认值（`hardwareAccelerated` 等）、`maxSdkVersion`；复核 legacy storage 与 `installLocation` 策略。
8. 资源清理：未使用字符串、`translatable="false"` 翻译、不可达 PNG、`mipmap-anydpi` 重命名、photoshoot monochrome；同步清理 `lint.xml` 失效路径并恢复 `UnusedResources`。
9. 合并重复 `shellQuote`/`OnResultListener1`/`logV`；清理 minSdk 23 遗留分支与注释。
10. 过时 API 逐个替换（`IntentCompat`、`FileObserver(File)`、`getBitmap`、`RECEIVER_NOT_EXPORTED`、`startForegroundService`）。
11. 构建卫生：`nonTransitiveRClass=true`、删根 `buildscript`、试删 jitpack、monitor 版本入 catalog、签名配置去重、lint targetSdk 去重。
12. 依赖跟进：Accompanist 替换、icons-extended 方案、zxing 注释/版本、aboutLibraries 稳定版、评估 OkHttp 5。
13. 主题补 `windowBackground`/SplashScreen，消除冷启动闪白。

**第 3 批（P3，独立设计）**

14. ViewModel/SavedStateHandle 与 Onboarding Serializable 迁移。
15. 单 Activity Nav3 与 Settings 整合。
16. 偏好入口统一与 DataStore 评估。
17. Baseline Profile、截图测试、ktlint/detekt、调试夹具标注。

## 8. 附录

### 8.1 现有 lint 警告分类

来源：修复前的 `app/build/reports/lint-results-debug.txt`（0 errors / 322 warnings / 7 hints）；修复后为 0 errors / 59 warnings，见 9.4。

| 类别 | 数量 | 说明 |
|---|---:|---|
| `Untranslatable` | 259 | 7 个 `translatable="false"` 字符串仍出现在 37 个翻译 locale 中 |
| `UseKtx` | 42 | 28 处 `SharedPreferences.edit`，14 处 `String.toUri` |
| `ObsoleteSdkInt` | 6 | 3 处 `tools:targetApi="24"`、BootReceiver 死分支、main/debug 的 `mipmap-anydpi-v26` |
| `DiscouragedPrivateApi` | 3 | WebGuiActivity 的 `mX509Certificate`、`mLoadedApk`、`mReceivers` 反射 |
| `ImpliedQuantity` | 2 | `values-sr`、`values-be` 复数缺占位符 |
| `ApplySharedPref` | 2 | SafBridge 的 `commit()` |
| `DiscouragedApi` | 2 | `screenOrientation="unspecified"`（Android 16 起忽略固定方向） |
| `UseTomlInstead` | 1 | `androidx.test:monitor:1.8.0` 硬编码 |
| `UnspecifiedRegisterReceiverFlag` | 1 | ReceiverManager 的旧分支 |
| `SetJavaScriptEnabled` | 1 | WebViewScreen（外部页面） |

`UseKtx` 的 42 条属于低风险纯改写，可在清理批次中顺手处理；`ApplySharedPref` 中的 `commit()` 在 SafBridge 映射持久化路径上可能是有意为之（立即落盘），修改前需确认语义。

### 8.2 关键文件索引

- 构建与依赖：`gradle/libs.versions.toml`、`app/build.gradle.kts`、`gradle.properties`、`settings.gradle.kts`、根 `build.gradle.kts`
- Manifest/资源：`app/src/main/AndroidManifest.xml`、`app/src/main/res/xml/locales_config.xml`、`app/lint.xml`、`app/src/main/res/mipmap-anydpi/`
- 导航：`app/src/main/java/com/nutomic/syncthingandroid/ui/nav/`、`ui/ActivityHost.kt`、`activities/MainActivity.kt`
- 服务层：`service/EventPoller.kt`、`service/RunConditionMonitor.kt`、`service/ReceiverManager.kt`、`util/Util.kt`
- WebView：`activities/WebGuiActivity.kt`、`ui/screens/webgui/WebGuiScreen.kt`（原 `WebViewActivity` 链路已删除）
- 测试：`app/src/test/java/com/nutomic/syncthingandroid/`（35 个文件 / 266 个 `@Test`）

## 9. 修复状态（2026-12-03 实施）

P1 与 P2 已全部实施；P3 未动。

### 9.1 P1

- `locales_config.xml` 全部改为合法 BCP-47：`ca-ES`、`es-MX`、`pt-BR`、`zh-CN`、`zh-TW`、`id`、`he`；保留 `en-GB`（本身是合法标签，资源解析到默认英文；保留可避免已选择该语言的用户在升级后失去选项）。
- `EventPoller` 删除媒体库记录：Android 11+ 改用 `MediaScannerConnection.scanFile`（现代扫描器在 `reconcileAndClean()` 中按路径对账删除，scoped storage 下不再允许直接改 `DATA` 列）；API 26–29 走原有的按 `DATA` 列 `ContentResolver.delete`（Android 10 上 `requestLegacyExternalStorage` 仍生效，且能覆盖扫描器对账会跳过的空 `FORMAT` 行）。
- `WebGuiActivity`：删除废弃的 `shouldOverrideUrlLoading(WebView, String)` 重载与过时注释；代理清理改用 `androidx.webkit` 的 `ProxyController`/`ProxyConfig.addDirect()`，并在代理覆盖生效后再加载 URL；API 29+ 使用 `SslCertificate.getX509Certificate()`，26–28 保留反射回退；新增 `onRenderProcessGone`，避免渲染进程崩溃时整个应用被系统杀死。
- 导出面：`PhotoShootActivity`、`LogActivity` 改为 `exported="false"`（删除无调用的自定义 action）；`AppConfigReceiver` 保留导出，并在 Manifest 注释说明其“广播控制服务”契约。
- 拍照：API 29+ 不再要求存储权限，仅要求相机权限；API 26–28 保留存储权限要求。

### 9.2 P2

- 删除 WebView 整条链路与 Nav3 `AppRoute.Log`/未使用导航 helper；保留 `LogActivity`/`LogScreen`。
- Manifest：删除 `PARENT_ACTIVITY`/`UI_OPTIONS`/`tools:targetApi`/`overrideLibrary`/`hardwareAccelerated`/`fullBackupContent`；`WRITE_EXTERNAL_STORAGE` 加 `maxSdkVersion="29"`；`installLocation`、`requestLegacyExternalStorage`、`preserveLegacyExternalStorage` 保留并注释（前者是产品策略，后两者在 Android 10 设备上仍影响直接文件访问）。
- 资源：删除 `suggest_file_manager_app_dialog_text`、7 个 `translatable="false"` 的翻译副本，以及 lint 新发现的 5 个未使用字符串；`mipmap-anydpi-v26` 合并为 `mipmap-anydpi`；删除不可达的密度 PNG；photoshoot 图标补 `<monochrome>`。
- `lint.xml`：删除失效的 layout/WebViewActivity 路径，恢复 `UnusedResources` 为 warning；`ImpliedQuantity` 对 `values-sr`/`values-be` 的 `file_name_title` 加说明性 ignore（该复数按 1 与 >1 选择标签，不接收格式化参数）。
- 构建：`nonTransitiveRClass=true`；删除根 `buildscript` 块；`monitor` 版本移入 catalog；签名配置解析去重；删除 `lint.targetSdk`。
- 重复代码：`shellQuote` 统一到 `Util`；新增共享 `util/OnResultListener1.kt`；新增 `util/logVerbose`，8 处私有 `logV` 改为一行委托。
- minSdk 26 遗留：`BootReceiver` 死分支、`RecentChangesActivity.keepHighest`、`RunConditionMonitor` 过时注释、WebGui 废弃重载全部清理。
- 过时 API：`IntentCompat`（ShareActivity）、`FileObserver(File)`（SafObservers）、新增 `util/WifiUtils.kt` 封装 Wi-Fi 信息读取（Android 12+ 为确保 SSID 可见保留 `WifiManager.connectionInfo`）、`BitmapFactory.inJustDecodeBounds` 加低采样解码（PhotoShoot）、`SyncthingService.isRunning` 替代 `getRunningServices`、`RECEIVER_NOT_EXPORTED`、9 处 `startService` → `startForegroundService`。
- 依赖：新增 `androidx.webkit:webkit:1.18.0`；移除 Accompanist Permissions；`zxing-core` 3.3.0 → 3.5.4 并删除过时注释/Dependabot pin；aboutLibraries 14.0.0-a01 → 15.3.0；OkHttp 4.12.0 → 5.5.1。
- 主题：`values/colors.xml` 与 `values-night/colors.xml` 增加 `window_background`（取 Material 3 默认配色的背景色），两个 `Theme.Syncthing` 显式引用；`ApplicationTheme` 在组合时按实际 App 主题重设窗口背景，避免强制 Light/Dark/AMOLED 时闪错色。

### 9.3 独立复核后的补充修正

实施完成后做了两轮独立复核（AOSP 源码核查 + `/code-review`），并据此修正：

- **前台服务崩溃（回归修复）**：`SyncthingService.onStartCommand` 在“存储权限被撤销”分支里直接 `stopSelf()`，而该服务可能由 `startForegroundService()` 启动；此时系统按 `fgRequired` 未满足处理，投递 `SERVICE_FOREGROUND_CRASH_MSG` 导致进程被杀。修复：先由 `NotificationHandler.showStoragePermissionRevokedNotification(service)` 调用 `startForeground()`（随后 `stopForeground(STOP_FOREGROUND_DETACH)` 让通知保留），再 `stopSelf()`。
- **媒体库删除分版本**：`/code-review` 指出 Android 10 的现代扫描器对账语句为 `FORMAT != ?`，`FORMAT` 为 NULL 的行不会被选中；因此 API 26–29 保留按 `DATA` 列的直删（Android 10 上 legacy storage 仍生效），Android 11+ 才使用 `scanFile`。
- **Wi-Fi SSID 可见性**：PR 复核发现 Android 12+ 的同步 `getNetworkCapabilities()` 返回可能隐藏 `WifiInfo` 中的 SSID，授予定位权限也不能保证白名单读取正确；`util/WifiUtils.getCurrentWifiInfo` 改回 `WifiManager.connectionInfo` 一次性读取。若将来改用现代接口，应通过带 `FLAG_INCLUDE_LOCATION_INFO` 的 `NetworkCallback` 缓存 SSID。
- **拍照结果校验**：`PhotoShootActivity` 先检查 `inJustDecodeBounds` 的宽高，再在 `Dispatchers.IO` 以最大边 1024 像素做低采样完整解码；解码失败删除临时 Uri 并走失败提示。Activity 生命周期取消时也清理临时文件。
- **广播启动前台服务**：`AppConfigReceiver` 的自定义广播（Tasker 等）不在 Android 12+ 的 FGS 后台启动豁免列表内；现在捕获 `IllegalStateException` 并记录日志，强制状态已持久化，服务下次启动时生效，不再崩溃接收器进程（这是既有行为，仅加保护）。
- **WebView 代理回退**：`WebViewFeature.PROXY_OVERRIDE` 不可用时（Android 8/9 上的旧 WebView）不再强改私有 API，改为直接加载并在代码注释中写明与旧实现的差异。
- **窗口背景基色**：`window_background` 与 `ApplicationTheme` 的常量改为 Material 3 默认配色的背景色（`#FFFFFBFE` / `#FF1C1B1F`），消除首帧与 Compose 背景的一帧色差。

### 9.4 有意保留 / 偏离原建议

- `material-icons-extended` 保持 1.7.8：上游已冻结，这是最后一个版本。迁移 71 个图标到按需 vector 或 Material Symbols 属于独立 UI 改造，本轮不做。
- `drawable-*/ic_stat_notify.png` 未改 vector：通知小图标是位图，替换会改变用户可见外观，留待单独验证。
- splits 的 `startParameter.taskNames` 判断未改：报告本身标注为“不改也能工作”。
- 13 个 Activity 的宿主样板未统一：报告标注为“优先级低”。
- `lint.xml` 中 `OldTargetApi`、`PrivateResource` 的历史 ignore 保留；当前构建不再产生这两类 warning，删除与否不影响结果。
- 资源目录仍为 `values-in`/`values-iw`：Android 资源限定符必须使用旧代码，而 `localeConfig` 必须使用 BCP-47；两者无法同时满足 lint 的名称映射，已在 `lint.xml` 对 Manifest 位置的 `UnusedTranslation` 做说明性忽略。
- `jitpack.io` 恢复，原因见第 6 节第 7 条。

### 9.5 验证结果

- `./gradlew :app:compileDebugKotlin :app:compileReleaseKotlin`：通过。
- `./gradlew :app:testDebugUnitTest`：通过。
- `./gradlew :app:lintDebug`：通过，0 errors / 59 warnings（修复前 0 errors / 322 warnings）。剩余 warning 均为既有项：`UseKtx` 40、`MissingQuantity` 11（翻译由 Weblate 维护）、`DiscouragedApi` 2（相机方向）、`ApplySharedPref` 2（SafBridge 有意立即落盘）、`DiscouragedPrivateApi` 1（API 26–28 证书反射回退）。
- `./gradlew :app:assembleDebug`：未完成，原因是环境缺少 Go 工具链（`:syncthing:buildNative` 报 `go is not available on the PATH`），与本次改动无关。

## 10. 复审（2026-12-04）：仍不够现代化的设计

方法：6 个维度（架构/Compose/服务层/构建/安全/资源）并行审计 + 3 组独立对抗性证伪，共 25 条原始发现，确认 24 条、驳回 1 条；主代理另独立核实 3 条。本节只记录 §9 之后仍然成立的问题；纯 bug 与格式偏好不在范围内。行号以 2026-12-04 的 HEAD（`3d0cb17b`）为准。本轮为只读复审，未重新运行构建与测试。

### 10.1 优先处理（P2）

| 问题 | 位置 | 说明与建议 |
|---|---|---|
| 编辑草稿无法跨进程死亡恢复 ✅ 2026-12-04 已修 | `ui/nav/EditStateStore.kt:24-28`、`activities/MainActivity.kt:103-113`、`AndroidManifest.xml:107-115` | back stack 用 `rememberSerializable`，草稿却只存在普通 `remember` 的内存 map；进程被回收后导航恢复到编辑路由，草稿按配置重新初始化，未保存输入静默丢失（`configChanges` 只覆盖旋转/尺寸变化）。**已实施**：`EditStateStore` 增加 `snapshot()`/`restore()`；新增 `EditDraftPersistence.kt`（草稿以 `AtomicFile` 原子写入应用私有目录，Bundle 只保留 UUID）与 `FolderEditDraft.kt`/`DeviceEditDraft.kt`（`@Serializable` 草稿，只存用户可编辑且不可再生的字段；`isSaving` 不重置为 true，共享列表快照精简为显示字段，`draftJson` 用 `encodeDefaults=false` 控制文件大小）；三个宿主 Activity 把 store 提升为字段，`onCreate` 组帧前从文件恢复、`onSaveInstanceState` 写文件并保存 UUID。**复审后加固**：①`initialized` 在廉价同步段（模型/prefs/通知分享）完成后、慢段（忽略列表、写探测）之前置位，避免 Nav3 路由覆盖取消 init 后永不持久化；慢段拆为 `loadFolderEditTail`，由独立 effect 重试，忽略列表读取失败时以 `ignoreListLoaded=false` 落盘、恢复后重取，不再整会话封锁持久化；②`restoredFromState` 标记恢复草稿：首次配置就绪时校验文件夹/设备仍存在（不存在则返回，避免保存复活已删实体），校验完成前拒绝保存；③设备页 `folderStatesLive` 门控：恢复的共享列表在 450ms rebase 前不允许保存，避免用旧快照整体覆写 Folder；④文件夹页 `deviceStates`/设备页 `folderStates` 增加 `touched` 并在刷新时保留用户勾选和加密密码（取消再勾选共享会以空密码重加设备，只有该状态还持有原密码）；⑤版本分类/新建分组对话框改用 `rememberSaveable`。前两轮独立对抗式复核共确认 16 条问题，均已修复；其后 279 个单测通过。另修复本次反馈的 2 条；本次追加改动尚未运行构建和测试。第二轮针对加固代码又发现 6 条：⑥恢复的**创建模式**草稿 `restoredFromState` 永不清除导致保存被永久拦截——改为创建模式在校验写探测后立即放行；⑦新建设备的恢复草稿原会绕过 `folderStatesLive` 门控、用最小 `Folder` 快照整体 PUT 覆盖所有文件夹——删除创建模式的特例，门控统一生效；⑧恢复的脏草稿不再重测写权限，路径/类型/忽略规则控件永久禁用——存在性校验后补一次 `checkWriteAndUpdateUI`，并以 `canWriteToPathKnown` 去重避免常规路径重复 fork 子进程；⑨重试的忽略规则读取会覆盖用户已输入并标记 `ignoreListNeedsUpdate` 的文本——抽 `fetchIgnoreList`，仅未编辑时写入，且读到即置 `ignoreListLoaded`；⑩忽略规则读取只在 `apiConfigLoaded` 变化时试一次——改为最多 4 次指数退避重试；⑪`restoredFromState` 在校验完成前就被清除，校验被取消时可绕过防复活检查——改为一律校验成功后才清除（取消则下次组合重试）。第三轮审查指出：⑫恢复的文件夹/设备草稿仍会整体写回旧模型，可能覆盖死亡期间新增的字段或共享——快照新增基线模型，保存时对比基线与草稿，仅将用户改过的字段递归合并到保存前最新配置；共享项只写入 `touched` 项；取不到最新对象时拒绝保存并保留草稿；⑬大草稿（例如超长 `.stignore`）可能超过 Binder 事务预算——草稿体改存应用私有 `AtomicFile`，系统 Bundle 只带 UUID，Activity 正常结束时清理文件。 |
| 服务未就绪时反复解析同一份 config.xml | `util/ConfigRouter.kt:25-35,211-220`、`util/ConfigXml.kt:75-78,226-240`、`ui/screens/home/HomeDataHost.kt:61-112`、`service/Constants.kt:196-198` | REST 未就绪时每次读取都 `loadConfig()`→重新打开并 DOM 解析 XML；HomeDataHost 在 fallback 状态下每 1 秒读 folders、每 3 秒读 devices，devices 循环还会再读一次 folders。建议按文件 mtime/配置版本缓存解析结果，并在写入后失效；HomeDataHost 从同一快照派生三份数据。 |
| 分组展开状态未暴露给 TalkBack | `ui/screens/home/HomeGroupCard.kt:108-120` | 标题行只有 `clickable`，箭头靠 `graphicsLayer` 旋转，语义树中没有展开/收起状态。建议改用 `toggleable(value = expanded, role = Role.Button)` 或补本地化 `stateDescription`。 |
| 返回箭头用“取消”作为读屏标签 | `DeviceEditScreen.kt:313`、`FolderEditScreen.kt:325`、`FolderPickerScreen.kt:150`、`SyncConditionsScreen.kt:128`、`LogScreen.kt:77`、`PhotoShootIntroScreen.kt:94` | 6 个屏幕的返回箭头 `contentDescription = android.R.string.cancel`，TalkBack 会读成“取消”而非“返回”；项目已有 `R.string.back`，其余 6 处（SettingsScaffold、WebGuiScreen、RecentChangesScreen、OnboardingScaffold、LicensesScreen 等）用法正确。统一改为 `R.string.back`。 |

### 10.2 架构与状态（P3）

- **状态恢复只覆盖拍照**：全仓仅 `PhotoShootViewModel` 一个 ViewModel；`OnboardingActivity` 仍用 Java `Serializable` 保存整块 UI state（`:53,224,232`），`EditStateStore` 自管草稿。建议按屏幕增量迁移，不必一次性重写。
- **SharedPreferences 混合期未结束**：`SharedPreferenceFlow.kt:18-54` 双向同步 Flow 与磁盘；`getDefaultSharedPreferences` 仍分布在 13 个文件（约 35 处入口）。建议先统一读写入口，再按偏好组迁移 DataStore。
- **多 Activity + 双 NavDisplay**：`MainActivity`（`:208`）与 `SettingsActivity`（`:103`）各维护一套导航与自适应 scene，另有 11 个宿主壳 Activity。全量单 Activity 化的主要阻塞是通知、分享、QS 磁贴、Web GUI 的系统入口与任务栈契约，需先设计 deep link 再迁移。
- **Nav3 补偿层不能盲删**：`EditStateStore` 与 `HomeDataHost` 的注释记录了 Nav3 1.1.3 的 entry 生命周期行为；升级 Nav3 后需逐项验证（覆盖编辑页草稿仍在、弹栈重开为空草稿、返回主页不闪空）再删。

### 10.3 服务层与数据流（P3）

- **RestApi 双层 API**：callback/fire-and-forget、suspend、StateFlow 三套风格并存（`:72-77,251-290,745-800`）；28 处 `synchronized(configLock)`；单线程 `Executors.newSingleThreadExecutor()`（`:222`）与协程并存；36 处 `!!`。建议逐端点迁到原生 suspend，配置收敛为单一 repository + 不可变快照 `StateFlow`。
- **SyncthingService 职责集中**：1225 行，同时负责任务生命周期、状态机、通知、REST 启动、证书、备份、run conditions；状态用 `enum State` + 手工 listener 集合，`@Volatile isRunning` 语义是“服务存活”而非“同步运行”。可保留 Service 作为系统适配器，逐步抽离管理器并发布 `StateFlow<State>`。
- **事件轮询取消不穿透到 HTTP**：`EventPoller.stop()` 只取消协程，`RestApi.getEvents`（`:1138-1166`）在 `restScope` 里发请求，底层 OkHttp call 不会随 `pollJob` 取消（`ApiClient` 本身支持取消）。影响有限（短轮询 GET），但可改为原生 suspend `getEvents` 或 `callbackFlow` + `awaitClose`。
- **UI 层轮询**：主页设备状态每 3 秒由 Compose 宿主主动拉取（`HomeDataHost.kt:83-112`），而 `RestApi.totalSyncCompletion` 已是事件驱动。可先把设备状态迁入服务层 `StateFlow`，Compose 只收集。
- **QS 磁贴可用性判断仍自相矛盾**（§4.5 遗留）：`QuickSettingsTileSchedule.onStartListening` 先 `bindService(BIND_AUTO_CREATE)`，随后 `setTileUnavailable()` 读取 `SyncthingService.isRunning`，而该值在 `onCreate` 即置 true——绑定本身会让“是否运行”变为真。建议改为读取持久化的用户开关或服务发布的真实运行状态，不要用绑定副作用判断。

### 10.4 UI、资源与 Manifest（P3）

- **前台反馈仍用 Toast**：65 处 `Toast.makeText`、0 处 Snackbar；主屏 SAF 重新授权、文件夹删除失败等都在前台流程中。建议先为 Compose 屏幕提供共享 `SnackbarHostState`，优先迁移可重试/失败类提示，不必机械替换全部。
- **未接入 SplashScreen API**：`themes.xml:3-5` 仍是平台 `Theme.Material.*` + `windowBackground`，无 `core-splashscreen` 依赖，`MainActivity` 未 `installSplashScreen()`；与已实现的 Material You/AMOLED 首帧策略仍有平台差异。
- **触控目标偏小**：`FolderRow.kt:138-151,200-222` 的冲突/重新授权徽标为 `Surface + clickable`，上下内边距 4dp、图标 14dp，实际点击高度约 24–28dp，低于 48dp。建议加 `minimumInteractiveComponentSize()` 或 `heightIn(min = 48.dp)`。
- **WebView 导航放行只比对 host**：`WebGuiActivity.kt:314-319` 对 `host == webGuiHost` 直接返回 false，未限制 scheme 与端口；目标虽固定 127.0.0.1，建议收紧为 scheme/host/port 全等，非 HTTP(S) 一律外部打开。
- **Manifest 死配置**：`MainActivity` 为 `exported="false"`（`:113`）却带 `QS_TILE_PREFERENCES` 与 `${applicationId}.MainActivity.EXIT` 两个 intent-filter（`:116-122`）。前者由 SystemUI 跨进程启动，`exported=false` 下不可达，且代码中无任何处理该 action 的逻辑；后者是显式 Intent（通知 PendingIntent 以本应用身份执行），filter 冗余。建议删除 filter，或在确需长按磁贴进入设置时显式导出并处理该 action。
- **翻译缺口**：`folder_delete_failed`（`strings.xml:776`，FolderEditScreen 使用）在全部 38 个 `values-*` 中均缺失，与 README “全语言 100% 覆盖”的表述不符；其余 7 个缺失键是 `<translatable="false">`，属 §9.2 的有意清理。
- **启动模式**：`OnboardingActivity`/`PhotoShootActivity` 使用 `singleInstance`（`:88,104`）。这是旧式写法，会让 Activity 独占任务栈；若仅为 QS 磁贴入口，建议改用 `singleTop`/`singleTask` 或显式 flag 表达意图（需真机复核对返回栈的影响）。
- **Release 也启用 StrictMode `detectAll()`**：`SyncthingApp.kt:27-32` 无 debug 门槛，`penaltyLog` 只记录日志，不致命，但属工程卫生问题；建议仅 debug 或只保留确有需要的检测项。

### 10.5 构建与工程（P3）

- **无代码风格工具**：无 ktlint/detekt/spotless，也无 `.editorconfig`；建议先接 ktlint 只检查模式，再设为 CI 必过。
- **测试分层缺口**：无 `androidTest`、macrobenchmark、baseline profile、截图测试；仅 Robolectric 单测 + 2 个 Compose UI 测试，CI 只在 Debug 跑单测。优先补少量 instrumentation 测试覆盖 SAF/前台服务/Activity 生命周期。
- **依赖校验与锁定缺失**：无 `verification-metadata.xml`、无 lockfile。建议先对 Google Maven/Maven Central 试点，再评估 JitPack（libsu）的维护成本。
- **依赖老化**：`zxing-android-embedded` 4.3.0 上游长期停更、无更高版本可升，短期只能做长期替换评估（CameraX + 扫码库）；`jbcrypt` 0.4 是最终版，`CVE-2015-0886` 已在其修复，无需迁移；`material-icons-extended` 冻结属已知项。

### 10.6 证伪与不建议改

1. **Release workflow 权限**：`common-build.yaml`/`common-sign.yaml` 均声明 `permissions: contents: read`，可复用工作流权限只能降级，写权限仅作用于 release 作业，现配置已是最小权限，无需修改。
2. **jbcrypt 不必升级**：0.4 无已知未修复 CVE，生成的 `$2a$` 哈希可被 Syncthing 接受。
3. **zxing 不能只按“版本旧”升级**：4.3.0 已是该封装最后一个版本，替换需要完整回归相机与 Activity 集成。
4. **Nav3 补偿层与 `useLegacyPackaging` 保留**：前者是 1.1.3 生命周期缺陷的应对，后者是原生核心解压执行的前提（§6.3），都不要随“清理”删除。

### 10.7 建议顺序

1. 修 4 条 P2：返回箭头语义、分组展开语义、ConfigRouter 解析缓存、编辑草稿 SavedStateHandle。
2. 清理 Manifest 死 filter，补 `folder_delete_failed` 翻译，收紧 WebView scheme/port。
3. 服务层按“设备状态 StateFlow → 事件取消穿透 → RestApi 单层化”顺序渐进重构。
4. 工程侧接入 ktlint 与少量 instrumentation 测试，再评估依赖校验。
