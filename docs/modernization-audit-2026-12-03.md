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
