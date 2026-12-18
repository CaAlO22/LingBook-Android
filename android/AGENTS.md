# 灵记 · Android 开发约定

遵守[仓库级约定](../AGENTS.md)。[使用说明](README.md) · [代码导航](../docs/architecture/README.md#android) · [构建与测试](../docs/development/README.md#android)

## 开始修改前

- 遵循 Kotlin 官方风格。ViewModel 使用 `@HiltViewModel` 注入 Repository 和 Service。Room 变更同步核对迁移注册、历史库、导入导出和同步映射。包名与应用 ID 均为 `com.lingji.app`。
- 新依赖先登记到[版本目录](gradle/libs.versions.toml)。网络层使用 Retrofit / OkHttp，模型请求直接使用 OkHttp。
- 新增或修改供应商必须遵循[供应商适配步骤](../docs/development/providers.md)。配置、请求策略、设置 UI 分开注册。禁止向 `SettingsScreen.kt` 添加供应商专属分支、在 `LLMService.kt` 按供应商拼接请求头或请求体、在 `Models.kt` 堆放模型预设。
- 改动同步后按[同步验证](../docs/development/sync.md)做模拟器端到端验证。主动任务遵守[v7 交接约定](../docs/architecture/agent-coordination.md)。
- 发布前按[发布流程](../docs/release/README.md)维护版本、完整更新日志、签名和各更新源。主版本号变更需要用户明确指示。

## 界面与资源

- 使用 Compose `MaterialTheme`。当前强制浅色，暖白纸张 `#FDFBF7`、主色 `#292524`，AI 强调色为 [Teal600](app/src/main/java/com/lingji/app/ui/theme/Color.kt)，标题使用 Serif。形状按 8、12、16、24 dp 分级。卡片用白色 surface、outlineVariant 细边框、1 dp 阴影和 16 dp 圆角。
- 底部 AI 输入栏保留左右边距和悬浮胶囊外观。`FloatingInputContainer` 管理 Haze 背景模糊、渐变遮罩和键盘动画，`GlassSurface` 负责半透明填充、边框、高光与阴影。
- UI 文案按功能分组维护在 [strings.xml](app/src/main/res/values/strings.xml)。
- Compose 绘制路径禁止手动调用 `bitmap.recycle()`。`onDispose` 执行时同一帧仍可能使用该位图。局部解码用 [rememberOwnedBitmapState / rememberDecodedBitmap](app/src/main/java/com/lingji/app/ui/components/BitmapRelease.kt)，进入 HTML 快照或 Coil 等共享缓存时用 `BitmapRelease.adoptShared` 登记，交由缓存管理。数据层仅在本地创建并用完的位图可自行释放。

## 验证与安装

- Android 代码或资源修改后，在本目录执行 `.\gradlew.bat :app:compileDebugKotlin`，并跑相关测试。使用 POSIX shell 时用 `sh gradlew` 代替 `.\gradlew.bat`。
- 有可用模拟器或设备时，按下方安装约定执行 `:app:installDebug` 同步最新 APK。遇到失败先解决本次改动引起的问题。没有可用设备，或外部环境阻塞时，记录原因及未覆盖的验证。
- 执行任何下载或安装操作前，必须先向用户二次确认，说明将要下载或安装的内容、来源和预计大小，获得明确同意后再执行。适用范围包括 SDK 组件、系统镜像、命令行工具、依赖和第三方二进制等。
