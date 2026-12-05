# 灵记 (Lingji) — 项目总览

> 本文档面向 AI 编码助手，汇总整个仓库的关键信息。修改任何与下述内容相关的文件、流程或约定后，请同步更新本文档。

灵记是一款**本地优先、AI 驱动的碎片化知识管理工具**：用户在“学科”下输入知识碎片，AI 会自动合并、整理成结构化 Markdown 笔记，并支持学习计划生成、页面索引与问答。

当前仓库为**单仓 monorepo**，包含 Android、桌面端、共享模块、同步服务端与仓库级工具：

- **`android/`**：原生 Android 版本，基于 Kotlin + Jetpack Compose + Room + Hilt + Retrofit/OkHttp；独立 Gradle 构建。
- **`desktop/`**：桌面版，Kotlin/JVM + Compose Desktop，模块 `:core`（指向 `../shared/core`）/ `:desktopApp` / `:syncServer` / `:packaging`；独立 Gradle 构建。
- **`shared/agent/`**：跨端共享 agent 源码（纯 Kotlin/JVM，无 Android/Compose 依赖）：工具协议、四字段工作流协议、`AgentLoop`、提示词与端口。Android 与桌面均通过 source dir 引入。
- **`shared/core/`**：桌面 JVM 核心（LLM、同步、Codec82、Windows 执行器），引入 `shared/agent`；含 AWT/PowerShell，不供 Android 引用。
- **`server/`**：零依赖 Python 同步服务端。
- **`tools/`**：仓库级脚本（更新日志、同步协议校验、一致性检查）。
- **`docs/`**：设计与迁移文档。

---

## 目录结构

```
lingji/
├── AGENTS.md              # 本文件（项目根级总览）
├── README.md              # 单仓说明与构建方式
├── android/               # Android 原生版本（独立 Gradle 构建）
│   ├── AGENTS.md          # Android 子项目开发约定
│   ├── app/               # 应用模块
│   ├── gradle/            # 版本目录与 wrapper
│   └── settings.gradle.kts
├── desktop/               # 桌面版（独立 Gradle 构建）
│   ├── desktopApp/        # Compose Desktop UI / 入口
│   ├── syncServer/        # 局域网同步服务
│   ├── packaging/         # 打包（MSI/EXE）
│   └── settings.gradle.kts  # include(":core") → ../shared/core
├── shared/
│   ├── agent/             # 跨端 agent（protocol/loop/prompt/workflow/tool/llm）
│   └── core/              # 桌面 JVM 核心（LLM/同步/Codec82/Windows 执行器）
├── server/                # Python 同步服务端
├── tools/                 # 仓库级脚本
└── docs/                  # 设计与迁移文档
```

> 实验、证据与历史快照（`desktop-spike`、`glass-spike` 等）位于仓库外 `I:/LingBook/` 的 labs 目录，不进入版本控制。

---

## 技术栈

### Web-Ling

| 层级 | 技术 |
|------|------|
| 运行时 / 框架 | React 19（通过 `index.html` 中的 importmap 引入 React 等 ESM CDN 包） |
| 构建工具 | Vite 6 + `@vitejs/plugin-react` |
| 语言 | TypeScript 5.8（`type: "module"`，ES Module） |
| 状态管理 | Zustand 5 + `persist` 中间件 |
| 本地存储 | IndexedDB（`services/db.ts`），并兼容迁移旧版 localStorage 数据 |
| 样式 | Tailwind CSS（通过 CDN 引入） |
| Markdown 渲染 | `react-markdown` + `remark-gfm` + `rehype-raw` + `rehype-sanitize` |
| PDF 导出 | `html2canvas` + `jspdf` |
| 动画 | `framer-motion` |
| 图标 | `lucide-react` |
| ID 生成 | `uuid` |
| 移动运行时 | HBuilderX HTML5+ (`plus` runtime)，用于原生 Android 文件选择器 |

### android

| 层级 | 技术 |
|------|------|
| 语言 | Kotlin 1.9.22 |
| UI | Jetpack Compose + Material 3 |
| 依赖注入 | Hilt 2.50 + KSP 1.9.22-1.0.17 |
| 本地存储 | Room 2.6.1 |
| 网络 | Retrofit 2.9.0 + OkHttp 4.12.0 + Gson |
| Markdown 渲染 | Markwon 4.6.2（core / tables / html / strikethrough） |
| 图片加载 | Coil 2.6.0 |
| 导航 | Navigation Compose 2.7.7 |
| 毛玻璃 backdrop blur | Haze 1.0.2（兼容 Compose 1.7） |
| 构建工具 | Android Gradle Plugin 8.3.0 |
| 最低 SDK | API 26（Android 8.0） |
| 目标 SDK | API 34 |
| Java / Kotlin target | 17 |

### desktop

| 层级 | 技术 |
|------|------|
| 语言 | Kotlin 2.3.21，toolchain 21 |
| UI | Compose Desktop（Material 3） |
| 构建 | Gradle Kotlin DSL，模块 `:core` `:syncServer` `:desktopApp` `:packaging` |
| 共享 agent | `shared/agent` source dir，`com.lingji.agent.*` 包；`:core`（`shared/core`）的 `verifyCorePurity` 禁止 android/dagger/compose 依赖 |
| Windows 工具 | `java.awt.Robot` + PowerShell 5.1 UIAutomationClient；窗口/焦点/UIA 脚本在 `shared/core/src/main/resources/com/lingji/core/agent/windows/` |
| 本地存储 | SQLite（`--data DIR` 下 `lingji.db`） |
| 网络 | Retrofit/OkHttp（与 Android 同源接口） |

> 桌面 agent 工具名/参数与手机端一致：`open_app`/`dial`/`open_settings`/`get_screen`/`click`/`pre_click`/`type_text`/`swipe`/`global_action`/`screenshot`/`share_text`/`wait`。`share_text` 不注册，`dial` 仅有 `tel` 协议处理器时注册。映射见 `shared/agent/README.md`。

---

## 关键配置文件

### Web-Ling

- **`package.json`**：项目元数据、脚本（`dev` / `build` / `preview`）、依赖与开发依赖。
- **`tsconfig.json`**：TypeScript 编译配置，`@/*` 路径别名映射到 `./*`，`target: ES2022`，`jsx: react-jsx`，`moduleResolution: bundler`。
- **`vite.config.ts`**：Vite 配置，开发服务器端口 `3000`、`host: '0.0.0.0'`；代理 `/api/xiaomi` → `https://api.xiaomimimo.com/v1`；注入 `GEMINI_API_KEY` 到 `process.env`。
- **`index.html`**：应用入口，通过 importmap 从 CDN 加载 React、Zustand、react-markdown 等依赖，内嵌 Tailwind CSS CDN 与自定义颜色主题。
- **`metadata.json`**：应用名称与描述的元数据文件。
- **`.env`**（需手动创建）：开发环境变量，当前仅使用 `GEMINI_API_KEY`。

### android

- **`build.gradle.kts`**（根）：声明 AGP、Kotlin、Hilt、KSP 插件版本，均 `apply false`。
- **`settings.gradle.kts`**：仓库配置（Google / Maven Central / Gradle Plugin Portal），项目名为 `Lingji`，包含 `:app` 模块。
- **`gradle/libs.versions.toml`**：版本目录，集中管理所有库版本与插件别名。
- **`gradle.properties`**：Gradle JVM 参数（`-Xmx4096m`）、并行构建、缓存、AndroidX、官方 Kotlin 代码风格。
- **`app/build.gradle.kts`**：应用模块配置，`namespace = "com.lingji.app"`，`compileSdk = 34`，`minSdk = 26`，`targetSdk = 34`，启用 Compose，`kotlinCompilerExtensionVersion = "1.5.8"`。
- **`app/src/main/AndroidManifest.xml`**：声明权限（INTERNET、NETWORK_STATE、CAMERA、读媒体图片、外部存储），主入口 `MainActivity`，以及 `FileProvider`。CAMERA 权限已补充 `<uses-feature android:name="android.hardware.camera" android:required="false" />`，避免 Chrome OS / 大屏设备上被推断为必需相机硬件。
- **`app/proguard-rules.pro`**：ProGuard 规则文件（当前未启用代码压缩）。

---

## 代码组织

### Web-Ling

- **`App.tsx`**：根组件，负责简单“路由”：设置页 ↔ 学科列表（`SubjectGallery`） ↔ 碎片学科（`FragmentSubject`）/ 笔记本学科（`NotebookSubject`）。处理 Android 返回键与 HBuilderX `plus` runtime 退出逻辑。
- **`types.ts`**：核心类型定义，包括 `APIProvider`、`SubjectType`、`AISettings`、`Fragment`、`NotebookPage`、`PageIndex`、`Subject`、`AppState`。
- **`store/useStore.ts`**：Zustand 全局状态，持久化到 IndexedDB；包含学科 CRUD、碎片管理、笔记本页面管理、处理状态等。
- **`services/llmService.ts`**：LLM API 调用，支持 OpenAI 兼容的 `/chat/completions` 与 `/responses` 端点，支持流式与非流式，支持图片多模态，内置合并碎片、重构笔记、学习计划、笔记问答等高级封装。
- **`services/db.ts`**：IndexedDB 原始封装（key-value）。
- **`services/nativeFile.ts`**：基于 HBuilderX `plus` runtime 的 Android 文件选择器与保存器，用于导入/导出 `.ling` 和 PDF。
- **`services/codec82.ts`**：`LING82GZ:` 前缀的 gzip + base82 压缩编码，用于分享/导出数据。
- **`services/embeddingService.ts`** / **`services/indexService.ts`**：页面索引与语义搜索相关。
- **`components/`**：UI 组件目录，主要组件包括 `SubjectGallery`、`FragmentSubject`、`NotebookSubject`、`NoteEditor`、`AIActionPanel`、`SettingsPage`、`ProcessingDialog` 等。
- **`hooks/`**：自定义 Hooks，如 `useAIAction.ts`、`useExport.ts`。

### android

采用分层架构，包名为 `com.lingji.app`：

- **`data/db/`**：Room 数据库（`LingjiDatabase`）、DAO、Entity。
- **`data/remote/`**：`LLMService`、`IndexService`、网络数据模型（`ChatModels.kt`）。
- **`data/repository/`**：`SubjectRepository`、`SettingsRepository`。
- **`data/file/`**：`FileManager`，基于 SAF（Storage Access Framework）导入/导出。
- **`di/AppModule.kt`**：Hilt 模块，提供 Database / DAO 实例。
- **`domain/model/`**：领域数据类 `Subject`、`Fragment`、`NotebookPage`、`AISettings` 等。
- **`ui/navigation/`**：`LingjiNavigation`（Navigation Compose）。
- **`ui/screens/`**：页面级 Composable（`SubjectGalleryScreen`、`FragmentSubjectScreen`、`NotebookSubjectScreen`、`SettingsScreen`）。
- **`ui/components/`**：可复用组件（`SubjectCard`、`FragmentList`、`NoteEditor`、`MarkdownView`、`InputCapsule` 等）。
- **`ui/viewmodel/`**：`SubjectViewModel`、`SubjectUiState`。
- **`ui/theme/`**：`Theme.kt`、`Color.kt`、`Type.kt`、`Shape.kt`。
- **`util/Codec82.kt`**：与 Web 版本算法一致的 Kotlin 编解码实现。

### desktop

- **`shared/core/src/main/kotlin/com/lingji/core/agent/`**：共享 agent 的平台适配（`:core` 模块目录在 `shared/core`）。
  - `desktop/DesktopAgentRuntime.kt`：`DesktopAgentRunner`、`DesktopAgentLlm`、`WindowsDeviceProfile`、提示词上下文。
  - `desktop/DesktopNoteTools.kt`：`list_subjects` / `list_folders` / `create_subject` / `create_page` / `list_pages` / `get_page` / `get_aggregated_note` / `move_subject_to_folder` / `move_folder_to_folder`（`DesktopNoteStore` 抽象，桌面由 SQLite 实现）。文件夹层级与计数走 `shared/agent` 的 `FolderTreeSupport`，移动校验与返回体走 `MoveSupport`，页面定位走 `PageLocatorSupport`，正文图片注入走 `NoteImageSupport`——渲染口径全在共享层，与手机端 `FolderTools` / `PageTools` / `NoteTools` 同返回。
  - `windows/WindowsExecutor.kt`：前台窗口、UIA 快照、Robot 截图、SendInput 点击/拖拽/滚轮、剪贴板粘贴、`openUrl`/`openApp`/`openSettings`/`globalAction`。
  - `windows/WindowsTools.kt`：与手机端同名同参的工具注册与返回格式。
  - `windows/*.ps1`：窗口/UIA/Chrome 聚焦脚本（ASCII-only，UTF-8 BOM 运行时写出）。
- **`shared/core/src/test/kotlin/.../WindowsToolSchemaTest.kt`**：工具 schema 与 Android 对齐回归测试。
- **`desktopApp/.../AgentTaskAutomation.kt`**：真实任务闭环与工具冒烟、证据落盘、SQLite 核验。
- **`desktopApp/.../data/repository/LibraryNoteStore.kt`**：把桌面笔记库适配为 `DesktopNoteStore`。

> `desktop-spike/wf-reuse` 的私有工作流实现已下架（`legacy/`，需 `LINGJI_WF_LEGACY=1`）；仅保留 `wf_lab/win32.py` 作为底层参照。生产代码不得引用它。

---

## 构建与运行命令

### Web-Ling

在项目根目录 `Web-Ling/` 下执行：

```bash
npm install
npm run dev      # 开发服务器 http://localhost:3000
npm run build    # 生产构建，产物输出到 dist/
npm run preview  # 预览 dist/ 构建产物
```

开发前需创建 `.env`：

```bash
GEMINI_API_KEY=your_api_key_here
```

> `vite.config.ts` 会将其注入为 `process.env.GEMINI_API_KEY` 与 `process.env.API_KEY`。

### android

在项目根目录 `android/` 下执行：

```bash
./gradlew :app:installDebug    # 安装 Debug APK 到已连接的模拟器/设备
./gradlew build                # 完整构建
./gradlew :app:assembleRelease # 构建 Release APK
```

启动应用：

```bash
adb shell am start -n com.lingji.app/.MainActivity
```

已连接设备列表：

```bash
adb devices
```

> Android 子项目的 `AGENTS.md` 明确要求：**每次完成代码/资源修改后，必须同步到当前运行的 Android 模拟器**，即先执行 `./gradlew :app:installDebug`。

### desktop

在 `desktop/` 下执行：

```bash
./gradlew :core:check         # 共享 agent/Windows 工具 schema 测试 + verifyCorePurity
./gradlew build               # 全量构建（含 :desktopApp）
./gradlew :desktopApp:run     # 本地运行
```

桌面 agent 验证入口（`desktopApp` 参数）：

```bash
# 工具冒烟：打开本地页并抓取界面
java -cp ... com.lingji.desktop.MainKt --agent-tools-smoke --agent-smoke-url <url>

# 真实任务闭环（问题可放 UTF-8 文件，避免 shell 截断）
java -cp ... com.lingji.desktop.MainKt --agent-task --data <新目录> \
  --agent-task-question-file <question.txt>
```

证据目录约定：每轮新建仓库外 `I:/LingBook/desktop-spike/evidence/<里程碑>/`，不覆盖旧证据；优先读库/日志，截图只截目标窗口。

---

## 开发约定

### 通用

1. **自然语言**：项目源码、注释、文档、字符串资源主要使用**中文**。
2. **数据模型**：
   - 学科类型 `SubjectType` 分两种：`fragment`（碎片模式）和 `notebook`（笔记本模式）。
   - AI 设置 `AISettings` 字段：`provider`（`'openai'` / `'doubao'` / `'xiaomi'`）、`baseUrl`、`apiKey`、`modelName`、`enableThinking`。
3. **LLM 端点规则**：`llmService.ts` 与 `LLMService.kt` 都会自动解析 baseUrl：若以 `/responses` 或 `/chat/completions` 结尾则直接使用；若匹配 `/vN` 则追加 `/chat/completions`；否则追加 `/chat/completions`。
4. **思考内容不可隐藏**：项目明确要求工作提示弹窗必须**完整展示模型的 reasoning/thinking/analysis 内容**，禁止过滤或隐藏。
5. **来源标注**：AI 合并碎片或重构笔记时，要求为由本次新碎片产生/修改的知识点添加来源标注，格式为 `【#编号】` 或 `【#编号1,#编号2】`。
6. **导出编码**：分享/导出使用 `LING82GZ:` 前缀 + gzip + base82 编码；解码时兼容纯 JSON。Web 与 Android 的 Codec82 算法需保持一致。
7. **连接测试**：`testConnection` 发送 `PING`，判断返回是否包含 `ok` 或 `pong`（不区分大小写）。

### Web-Ling

- 状态管理全部走 `useStore`（Zustand）。
- 数据持久化使用 IndexedDB（`services/db.ts`），`localStorage` 仅作迁移兼容，不主动删除旧数据。
- `nativeFile.ts` 依赖 HBuilderX `plus` runtime，桌面浏览器不可用。
- 使用 `@/*` 作为项目根路径别名。
- `type: "module"`，所有脚本使用 ES Module。
- `index.html` 使用 ESM CDN（aistudiocdn.com）加载 React、Zustand、react-markdown 等库；同时 `package.json` 也声明了这些依赖，因此本地构建与 CDN 运行并行存在。

### android

- 遵循 Kotlin 官方代码风格（`kotlin.code.style=official`）。
- 所有 ViewModel 使用 `HiltViewModel` 注入 Repository 与 Service。
- UI 层使用 Compose 的 `MaterialTheme`；当前默认强制 `darkTheme = false`。
- 视觉设计已与 Web 端对齐：暖白纸张背景 `Paper=#FDFBF7`、主色 `Primary=Stone800=#292524`、AI 强调色 `Tertiary=Purple600=#9333EA`；标题使用 `FontFamily.Serif`；形状采用 `small=8dp / medium=12dp / large=16dp / extraLarge=24dp`。
- 卡片统一为白底（`surface`）+ 细边框（`outlineVariant`）+ 1dp 阴影 + 16dp 圆角。
- 底部 AI 输入栏统一采用 **Floating Action Bar** 风格：不贴边，左右留边距、底部悬浮的圆角胶囊；`FloatingInputContainer` 使用 Haze 库的 `haze`/`hazeChild` 对输入栏后方的页面内容做真正的 backdrop blur 毛玻璃背景；`GlassSurface` 提供暖白半透明填充、白色边框、柔和弥散阴影与顶部/左右边缘高光；`FloatingInputContainer` 同时负责底部渐变遮罩与跟随键盘的平滑动画。
- 字符串统一放到 `app/src/main/res/values/strings.xml`，新增/修改 UI 文案需同步维护。
- Room 数据库当前版本为 `3`，已提供 `MIGRATION_1_2` 与 `MIGRATION_2_3`，`exportSchema = false`。
- 包名 `com.lingji.app`，应用 ID 相同。

---

## 测试策略

### Web-Ling

- **当前未配置任何测试框架、lint 或 CI**。`package.json` 中没有 `test` 脚本。
- 如需引入测试，请自行添加 Vitest / Jest / ESLint / Prettier 等工具。

### android

- 依赖中已包含测试基础：
  - `junit`（单元测试）
  - `androidx.test.ext:junit`（Instrumented 测试）
  - `androidx.test.espresso:espresso-core`
  - Compose UI 测试（`ui-test-junit4`、`ui-test-manifest`、`ui-tooling`）
- 当前 `android/app/src/test/` 已包含 300+ 单元测试（Codec82、LLMService、Repository、同步等），执行 `./gradlew :app:testDebugUnitTest`。
- 建议优先补充的测试：
  - `Codec82` 编解码正确性
  - `LLMService` 端点解析、错误解析
  - `SubjectRepository` / DAO 数据库操作
  - Compose 导航与关键屏幕 UI 测试

---

## 部署流程

> 发版规范（版本号递增规则、更新日志、打 tag、GitHub/Gitee Release）以 `android/AGENTS.md` 的「## 发布规范」为**主规范**，Android 与桌面端发版都遵循它；本节只列构建命令。

### Web-Ling

1. 配置 `.env` 中的 `GEMINI_API_KEY`。
2. 执行 `npm run build` 生成 `dist/`。
3. `dist/` 可作为静态站点部署；历史上也通过 HBuilderX 打包为 Android 应用。
4. 预览用 `npm run preview`。

### android

1. 在 Android Studio 或命令行执行 `./gradlew :app:assembleRelease` / `assembleDebug`。
2. 输出 APK 位于 `app/build/outputs/apk/`。
3. Debug 版本通过 `./gradlew :app:installDebug` 直接安装到连接设备。
4. Release 版本当前 `isMinifyEnabled = false`，未启用 ProGuard 混淆；正式发布前应评估启用 R8/ProGuard。

---

## 安全与隐私注意事项

1. **API Key 管理**：`GEMINI_API_KEY` 通过 Vite `define` 注入前端代码，会在构建产物中暴露。Web 版本没有后端代理，API 密钥随请求发送给模型服务商。**不要在生产环境中把高价值密钥硬编码或泄露到仓库**。
2. **Android 权限**：`AndroidManifest.xml` 申请了 CAMERA、READ_MEDIA_IMAGES、READ_EXTERNAL_STORAGE 等权限，实际使用时应遵循最小权限原则，并在运行时请求必要权限。
3. **网络明文**：应用使用 HTTPS 访问模型 API；开发时代理 `/api/xiaomi` 会转发到外部域名，注意代理目标的可信度。
4. **数据导出**：`LING82GZ:` 编码仅做压缩，**不做加密**。导出的 `.ling` 文件包含用户笔记全文，分享时需注意隐私。
5. **Markdown 渲染**：Web 使用 `rehype-sanitize` 对原始 HTML 做净化；Android 的 Markwon HTML 插件应谨慎处理不可信 HTML。

---

## 迁移状态（Web → Android）

`android/MIGRATION_PLAN.md` 详细记录了迁移方案，但项目状态已超越“计划”阶段：Android 版本的完整数据层、网络层、ViewModel、Compose UI 与导航均已实现并可用。最近一次美化后，Android 端在主题色、字体、圆角、卡片/气泡/胶囊输入等视觉元素上已与 Web 端基本一致。

数据互通方面，Android 端已支持通过 `Codec82` 导入/导出 `.ling` 编码与纯 JSON，并兼容 Web 端导出的碎片类型笔记；同时支持碎片（`fragment`）与笔记本（`notebook`）两种本地学科类型的导入/导出。学科列表、学科详情（碎片/笔记本）以及设置页均提供剪贴板导入/复制导出入口。

后续工作主要集中在：

- 补充单元测试与 UI 测试。
- 评估并启用 Release 构建的代码压缩。
- 如需保留 Web 版本，应保持 Web 与 Android 的数据模型、LLM 提示词、Codec82 算法同步。

---

## 给 AI 助手的快速检查清单

修改代码前，请确认你正在操作的子项目：

- [ ] 是否改动了共享概念（`Subject`、`Fragment`、`AISettings`、`Codec82` 算法、LLM 提示词、`shared/agent`）？如果是，请同步检查其他端是否需要对齐。
- [ ] 修改 `Web-Ling` 后，执行 `npm run build` 验证是否通过。
- [ ] 修改 `android` 后，执行 `./gradlew :app:installDebug` 同步到模拟器，并考虑是否需要更新 Room 迁移。
- [ ] 修改 `desktop` 或 `shared/` 后，执行 `cd desktop && ./gradlew build`（含 `:core:test` 与 `verifyCorePurity`）；共享协议/提示词变更需同时回归 Android。
- [ ] 新增依赖时，Android 需在 `gradle/libs.versions.toml` 中登记并在 `app/build.gradle.kts` 引用；Web 需更新 `package.json` 与 `index.html` 的 importmap（如通过 CDN 加载）。
- [ ] 更新任何构建命令、环境变量、权限、依赖版本后，请同步更新本 `AGENTS.md`。
