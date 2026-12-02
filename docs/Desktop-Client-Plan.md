# 灵记（LingBook）桌面端调研与开发方案

> 版本：v2 决策稿  
> 日期：2026-12-02  
> 状态：四项关键决策已拍板；P0 选型验证已完成，证据见 `desktop-spike/P0-VERIFICATION.md`。  
> 调研对象：`I:\LingBook`（`Andriod-Ling/` 为主线，`-Ling-main/` 为旧 Web 原型）。

---

## 0. 结论摘要

### 0.1 已拍板的四项决策

1. **技术栈：Compose Multiplatform（Kotlin/JVM）**，不选 Electron/Tauri/Flutter。
2. **目标系统：Windows 先行，且 v1 仅 Windows**；macOS/Linux 暂不投入。
3. **同步服务端形态：桌面端内置常驻，Ktor 同进程为主**；Python 版保留为参考实现与独立部署形态。
4. **v1 范围：一次性对齐 Android 3.0 全部能力**，不再按 MVP 假设排期；Android 专属能力（手机操控/无障碍/灵动岛）在桌面做等价映射或明确标注 N/A。

### 0.2 决策后的核心结论

1. **主选型维持 CMP，不改道。** P0 已在 Windows 11 + JDK 21 上完成真实编译与运行验证：
   - Markdown 表格/GFM **达标**；
   - LaTeX 块级渲染 **有条件达标**（jlatexmath 质量好，行内公式需适配）；
   - 原生内联 HTML **不达标**（样式被剥离、`<br>`/`<div>` 丢失），需要“白名单降级 + 可选 WebView”；
   - 中文输入法 **有条件达标**（输入/提交可用，候选窗固定在屏幕右下角、组合态拼音会进入 `onValueChange`）；
   - 10k 笔记列表 **达标**（生成 50–54ms、随机跳转均值 20–22ms、堆约 12.5MB）；
   - 与 Python v4 服务端 **15 项协议用例全部通过**。
2. **同步协议继续复用，不重新设计。** v4 的 LWW + 墓碑 + rev 游标 + 版本闸门已在桌面端用 OkHttp 实测通过；桌面端只重写存储适配与配置层。
3. **内置服务端从 P3 前移到 P2。** 桌面端定位是“客户端 + 宿主”，服务端必须尽早可用，才能让 Android 连上桌面完成双端闭环；Ktor 同进程为目标，单进程 + 托盘常驻。
4. **工程量必须按 full scope 重估：单人约 31–36 人周（约 8–9 个月，上限 40 周）**，其中第 10 周本地编辑可用、第 14 周“笔记 + 同步 + 内置服务端”形成双端闭环；AI 主链路与 Android 3.0 全量能力（Agent 57 工具、记忆/日记/习惯、dream、工作流、MCP、提醒）是后段主要成本。
5. **最大风险从“选型是否成立”转为“full scope 的范围控制 + CMP 输入法/HTML 缺口 + Kotlin 2.x 迁移”。** 选型本身已通过 P0，但“一次对齐 3.0”会显著放大 UI 与平台适配工作量。
6. **Windows-only 降低了打包复杂度**：只做 MSI + 便携 zip，不需要 macOS 公证/Linux 包格式；但代码签名、自动更新、单实例、托盘、防火墙引导仍需在 P5 前完成。

> P0 详细数据、截图与复现命令：`desktop-spike/P0-VERIFICATION.md`。


---

## 1. 仓库现状核查

### 1.1 仓库真实结构与文档偏差（重要）

| 项目 | 根 `AGENTS.md` 的描述 | 实际情况 |
|---|---|---|
| Web 版本 | `Web-Ling/`，React 19 + Vite，较完整 | 实际目录是 `-Ling-main/`，仅 2,950 行、13 个组件，是早期原型，远落后于 Android 3.0 |
| Android 版本 | Kotlin 1.9.22、Room v3、功能较简单 | 实际 Kotlin 1.9.24、AGP 8.7.0（未提交）、compileSdk 36（未提交）、**Room v36**、v3.0.0（versionCode 62） |
| 功能范围 | 学科/碎片/笔记本/学习计划 | 已扩展出 Lingent 助理、57 个 Agent 工具、记忆/日记/习惯、工作流、MCP、待办提醒、手机操控、云同步等 |
| 同步 | 未提及 | **已经完整实现**：客户端 + Python 服务端 + 管理台 |

结论：

- 桌面端功能基线**只能以 `Andriod-Ling/` 为准**；根 `AGENTS.md` 和 `-Ling-main/` 都不能作为需求来源。
- 旧 Web 原型只有 2,950 行（`components/SubjectDetail.tsx` 991 行最大），**不存在“复用 Web UI 做 Electron”这条路**。
- 当前工作区有 18 个未提交文件（含 AGP 8.7、compileSdk 36、Manifest、DB 等），开工前应先收敛到干净提交，避免桌面分支与在研改动混在一起。

### 1.2 技术栈与代码规模

`Andriod-Ling/` 主源码：**286 个 Kotlin 文件，48,503 行**。

| 模块 | 文件数 | 行数 | 说明 |
|---|---:|---:|---|
| `ui/` | 98 | 25,441 | 页面、组件、聊天、设置；Android 依赖最重 |
| `domain/` | 56 | 7,452 | 模型、供应商、工具、工作流、dream、记忆策略 |
| `data/db/` | 55 | 2,937 | Room 实体、DAO、36 版迁移 |
| `data/remote/` | 21 | 2,908 | LLMService、工具调用、更新检查、MCP 相关 |
| `data/sync/` | 8 | 1,827 | 同步引擎、配置、协议、模型目录、局域网扫描 |
| `data/dream/` | 9 | 1,886 | “灵记想说”后台整理、习惯、免打扰 |
| `data/reminder/` | 9 | 1,145 | 闹钟、通知、灵动岛、执行服务 |
| `data/phone/` | 7 | 1,096 | 无障碍、截屏、手势 |
| `data/repository/` | 3 | 972 | Subject/Settings/Changelog 仓库 |
| `data/mcp/` | 2 | 423 | MCP Streamable HTTP 客户端 |
| `data/file/` + `data/pdf/` | 4 | 498 | SAF 导入导出、PDF 转笔记 |
| `util/` | 6 | 690 | Codec82 等 |

技术栈（`gradle/libs.versions.toml`、`app/build.gradle.kts`）：

- Kotlin **1.9.24**；Jetpack Compose BOM **2024.10.00**；Compose 编译器 **1.5.14**；Material3 1.2.0。
- Room 2.6.1 + KSP；Hilt 2.50；OkHttp 4.12 / Retrofit 2.9 / Gson。
- Markwon 4.6.2（core/tables/html/latex/strikethrough/image）；Coil 2.6；Haze 1.1.1。
- 导航 `navigation-compose` 2.8.9；协程 1.7.3。
- minSdk 26 / targetSdk 34 / compileSdk 36。

### 1.3 核心功能清单（以代码为准）

| 领域 | 功能 | 代码证据 | 桌面端计划 |
|---|---|---|---|
| 学科 | 三种类型：碎片 / 笔记本 / 待办 | `domain/model/Models.kt` `SubjectType` | P1 |
| 碎片 | 添加、编辑、AI 整理、重构、学习计划、回退 | `ui/screens/FragmentSubjectScreen.kt`；`LLMService.mergeFragment/refineNote/generateStudyPlan` | P2（CRUD 在 P1） |
| 笔记本 | 多页面、Markdown 编辑/预览、插图、页索引、全文/语义搜索、目录 | `NotebookSubjectScreen.kt`、`PageIndexEntry`、`IndexService.kt` | P1 |
| 文件夹 | 嵌套文件夹、排序、解散 | `FolderEntity.parentId`、`FolderScreen.kt` | P1 |
| 待办 | 重复规则、清单提醒、自动排序 | `TodoItem`、`TodoRepeat`、`TodoSubjectScreen.kt` | P1 |
| 首页 | Lingent 助理 / 卡片列表 / 聚合页 | `HomePageMode`、`ui/chat/`、`HomeAggregationPage.kt` | P2 |
| AI 对话 | 流式、思考内容完整展示、页面/整本笔记问答、消息编辑/重试 | `LLMService.streamChatWithTools`、`ui/chat/` | P2 |
| Agent | 13 类、约 57 个工具名（笔记/页面/碎片/待办/搜索/记忆/日记/习惯/提醒/手机/工作流…） | `domain/tool/`、`ToolRegistry.kt` | P2 子集，P5 全量 |
| 记忆 | 长期记忆、日记与修订、习惯与审计、印象、档案线索 | `data/db/entities/*`、`MemoryScreen.kt` | P2/P5 |
| 灵记想说 | 停笔整理、每日深度整理、闲聊/紧急主动消息、免打扰 | `domain/dream/`、`data/dream/` | P5（桌面可做托盘通知版） |
| 通知 | 待办提醒、助理定时通知、Android 16 灵动岛 | `data/reminder/`、Manifest | P2（系统通知） |
| 工作流 | Markdown 节点图、运行历史、节点跳转 | `domain/workflow/`、`WorkflowScreens.kt` | P5 |
| MCP | Streamable HTTP、工具并入助理 | `data/mcp/`、`McpScreen.kt` | P2（客户端可复用） |
| 模型 | 8 家供应商、思考档位、余额查询、服务器下发模型目录 | `domain/provider/`、`ModelCatalogRepository.kt` | P1 |
| 导入导出 | `.ling`（LING82/LING64）、纯 JSON、PDF 转笔记、PDF 导出 | `FileManager.kt`、`Codec82.kt`、`PdfNotebookImporter.kt` | P1 |
| 云同步 | 三分类开关、增量、冲突、覆盖/恢复 | `data/sync/`、`server/` | P1 客户端 / P3 服务端 |
| 更新 | GitHub/Gitee 双源、Token、APK 安装 | `UpdateChecker.kt` | P4 改造为桌面更新 |
| 手机操控 | Intent / 无障碍 / 截屏三轨 | `data/phone/`、`domain/tool/phone/` | 不做（或 P5 桌面自动化替代） |
| 指针适配 | 鼠标翻页、滚轮、方向键光标、折叠屏 | `ArrowKeyCursorBehavior.kt`、`MouseWheelPaging.kt`、`docs/landscape-image-mouse-foldable-research.md` | 桌面交互语义可借鉴 |

### 1.4 数据模型与存储

- Room 数据库版本 **36**，迁移链 1→36（`data/db/LingjiDatabase.kt`），`exportSchema = false`，默认 WAL。
- **28 张实体表**：
  `subjects`、`fragments`、`notebook_pages`、`folders`、`todo_items`、`home_conversations`、`home_messages`、`home_fragments`、`subject_summaries`、`diary`、`diary_revisions`、`note_revisions`、`settings`、`model_configs`、`sync_tombstones`、`agent_memories`、`agent_notices`、`agent_workflows`、`workflow_nodes`、`workflow_runs`、`workflow_run_messages`、`mcp_servers`、`dream_state`、`habits`、`habit_audit`、`impressions`、`profile_clues`、`say_candidates`。
- 模型特征：
  - `SubjectEntity` 把页索引 JSON 存在单列 `pageIndexJson`，页面内容含内联 Base64 图片（data URI），因此单条记录可能很大。
  - `settings` 是单行 `singleton`，不与云同步。
  - 所有同步表都有 `updatedAt`，删除通过 `sync_tombstones` 传播。
  - 主键统一完整 UUID（`Models.kt` 注释明确放弃 8 位短 ID）。

### 1.5 已有云同步（客户端 + 服务端）

**协议**（`server/lingji_sync_server.py` 头部注释、`data/sync/SyncProtocol.kt`）：

- `GET /api/ping` → `{ok, serverTime, schemaVersion}`
- `GET /api/model_catalog?version=` → 模型目录（版本未变只回 `unchanged`）
- `POST /api/sync` → `{deviceId, schemaVersion, lastRev, changes, tombstones}`，响应 `{rev, schemaVersion, changes, tombstones}`
- `POST /api/sync/reset` → 覆盖云端（清空指定表）
- 管理台 `GET /admin` + `/api/admin/*`

**合并规则**：Last-Write-Wins（按 `updatedAt`），墓碑 `deletedAt >= updatedAt` 时删除胜出；服务端只解析 `id/updatedAt`，其余字段原样透传。

**同步表白名单（v4，共 11 张）**：

| 类别 | 表 |
|---|---|
| 笔记（`syncNotes`） | `subjects`、`fragments`、`notebook_pages`、`folders`、`home_conversations`、`home_messages`、`diary`、`subject_summaries`、`todo_items` |
| 模型（`syncModels`） | `model_configs` |
| 令牌（`syncTokens`） | `app_settings`（单行，GitHub/Gitee Token） |

**版本纪律**：

- 客户端 `SCHEMA_VERSION = 4`；服务端 `SCHEMA_VERSION = 4`。
- 服务端低于客户端 → **客户端拒绝本轮同步，一个字节都不上传**（`SyncProtocol.isServerCompatible`）。
- 客户端高于服务端？服务端返回 409 `server_outdated`。
- 新增/删除同步表或改字段语义必须 +1，否则旧服务器会静默丢弃新表。

**可靠性设计**：仅在服务端成功后推进 `watermark / lastRev`；失败下轮全量重发；watermark 取本轮推送+应用的最大时间戳，避免回声；单条应用失败只跳过该条。

**当前不同步的数据**（跨端能力缺口）：

- 助理记忆、日记修订、习惯/审计、印象、档案线索；
- 定时通知、dream 状态、主动消息候选；
- 工作流及其运行历史；
- MCP 服务器配置；
- `settings`（首页模式、免打扰等）；
- 撤销历史（`note_revisions`）；
- 页面本地索引的“构建状态”（但索引 JSON 随 subject 同步）。

**安全现状**：

- 服务端鉴权是可选的单一 Bearer Token（`Authorization: Bearer <token>`），**没有账号体系、没有用户隔离**；一个服务端就是一份数据。
- 纯 HTTP，无 TLS。
- 请求体上限 64MB。
- 勾选“云同步模型配置”会把 **API Key 明文**同步到服务端 SQLite；勾选“访问令牌”会把 GitHub/Gitee Token 明文同步（`strings.xml` 504–510 行有提示）。

### 1.6 服务端现状

- 单文件 1,621 行 Python，仅标准库，Python 3.8+ 可跑（`server/lingji_sync_server.py`）。
- SQLite 三张核心表 `entities / tombstones / meta`，另有 `change_log` 与管理台、`model_catalog`。
- 内置管理台（第 999 行起，零依赖 HTML/JS），可查看实体、墓碑、变更日志、删单条、清表。
- CLI 支持 `--dump-catalog` / `--import-catalog`，模型目录可热更新。
- Android 设置页支持“扫描局域网服务器”：在 /24 网段 1–254、按配置端口扫描，识别 `/api/ping` 的 `serverTime`。

### 1.7 可复用性评估（决定技术选型的核心依据）

| 模块 | 规模 | Android 依赖 | 复用判断 | 说明 |
|---|---:|---|---|---|
| `data/remote/LLMService.kt` | ~30KB | **0** | **直接复用** | OkHttp + Gson，OpenAI 兼容与 `/responses`，流式、工具调用、多模态、8 家策略 |
| `data/remote/sync/SyncApi.kt` | 8.7KB | **0** | **直接复用** | 手写 OkHttp，包含 ping/catalog/sync/reset/局域网探测 |
| `data/sync/SyncProtocol.kt` | 1.7KB | 0 | **直接复用** | 版本规则 |
| `data/sync/SyncRepository.kt` | 46.6KB | 6（Log/Context/提醒调度） | **高，需接口化** | 增量收集、推拉、回声水位线、覆盖/恢复——最有价值的逻辑 |
| `util/Codec82.kt` | ~5KB | 0（java.util） | **直接复用** | `LING82GZ:` / `LING64GZ:` + gzip |
| `data/mcp/` | 423 行 | **0** | **直接复用** | Streamable HTTP 客户端 |
| `domain/provider/` | 8 家 | 仅 `@StringRes` | **高，需去资源化** | 配置/模型/思考档位/余额解析 |
| `domain/model/` | 15KB | 0 | **高** | 纯数据类与业务函数 |
| `domain/tool/`（除 phone/notice） | 多类 | `Context` 出现在注册表 | **中高** | 工具实现依赖 Repository；需平台能力接口 |
| `domain/workflow/` | — | `Context` | **中** | 运行器逻辑可复用，手机节点不可用 |
| `domain/dream/` | — | 1 处 `NotificationManager` | **中** | 策略可复用，通知需替换 |
| `data/db/entities` + `dao` | 55 文件 | Room 注解 | **中** | Room KMP 可共享；桌面可新建 schema |
| `data/repository/SubjectRepository.kt` | ~1KB 级 | 1 处 `Log` | **中** | 业务规则多（撤销、待办排序），建议抽接口 |
| `ui/` | 25.4k 行 | **112 处** | **低** | Markwon/AndroidView/WebView/无障碍/相机/SAF，必须重写 |
| `data/phone`、`data/reminder`、`data/permissions` | 2.4k 行 | 深度 Android | **不复用** | 桌面用托盘/系统通知替代 |

**量化结论**：不经改造可直接复用约 **4–5k 行**（LLM、SyncApi、Codec82、MCP、模型）；做一次核心层抽离后可复用约 **15–18k 行**（再加 SyncRepository、工具层、工作流、仓库规则）。UI 的 25.4k 行无论如何都要重写。

---

## 2. 桌面端技术选型

### 2.1 评估口径

1. 核心业务逻辑复用率（LLM / 同步 / Agent / 工作流）。
2. 文本渲染保真度（Markdown、表格、代码、LaTeX、内联可交互 HTML）。
3. 桌面集成（托盘、通知、文件关联、拖放、剪贴板、快捷键、单实例）。
4. 内置同步服务端的实现与打包难度。
5. 打包、签名、自动更新、体积。
6. 团队成本与长期可维护性（是否会形成第二套业务逻辑）。
7. 未来是否能与 Android 统一 UI（可选加分项）。

### 2.2 候选对比

| 方案 | 逻辑复用 | UI/渲染保真 | 桌面集成 | 内置服务端 | 打包/更新 | 体积 | 主要代价 |
|---|---|---|---|---|---|---|---|
| **Compose Multiplatform 1.13（Kotlin/JVM）** | **高（15–18k 行）** | 中（Markdown/LaTeX 有库，HTML 需 CEF） | 中（AWT 托盘/通知需平台适配） | **高（Ktor 同进程）** | 中（jpackage，更新需自研） | 中（含 JRE 约 120–200MB） | Kotlin 2.1+ 升级、UI 重写、桌面生态较新 |
| Electron + React/TS | 无（需重写约 15k 行） | **高（浏览器原生）** | 高 | 高（Node 进程） | **高（electron-updater）** | 大（约 150MB+） | 第二套业务逻辑，长期双维护 |
| Tauri 2 + React/TS | 无 | **高（WebView2/WebKit）** | 高 | 中（Rust axum 或 Node sidecar） | **高（内置 updater）** | 小（约 10–20MB） | Rust 学习成本 + 逻辑重写 |
| Flutter Desktop | 无 | 中（Markdown/LaTeX 需 WebView） | 高 | 中（Dart shelf） | 中高 | 中（约 40–80MB） | Dart 重写；未来可统一移动端 |
| .NET（Avalonia/WPF） | 无 | 中 | 高（Windows） | 高（ASP.NET Core） | 中 | 中 | 完全重写；跨平台仅 Avalonia |
| 纯 Web/PWA | 无 | 高 | 低（无托盘/本地文件受限） | 需另起服务 | 低 | 极小 | 不满足“桌面客户端 + 本地服务” |

外部事实核对：

- Compose Multiplatform **1.13.0** 支持 Windows 10（x86-64/arm64）、macOS 13 **arm64**、Ubuntu 20.04、iOS 14、Web；桌面运行时 JDK 11+，**打包需要 JDK 17+**；从 1.8 起要求 **Kotlin ≥ 2.1**（见 Kotlin 官方兼容性文档）。
- Room 2.7+ 已支持 KMP（含 JVM/Desktop），Room 3.0（2026-03）把 KMP 作为一等目标；桌面可用 `SQLiteDriver`。
- Compose Desktop 没有官方自动更新器（jpackage 只负责生成 MSI/DMG/DEB）；Tauri 2 与 Electron 均内置 updater。
- CMP 生态已有 Markdown 渲染器（mikepenz/multiplatform-markdown-renderer）、原生 LaTeX 库、以及基于 CEF 的 compose-webview-multiplatform，可覆盖现有 Markwon + MathJax + 内联 HTML 的主要场景。

### 2.3 已定选型：Compose Multiplatform + 共享 JVM core + Ktor 服务端

> 2026-12-02 已拍板：CMP（Kotlin/JVM）、Windows-only、内置 Ktor 常驻、v1 full scope。以下不再作为“候选推荐”，而是决策依据与必须接受的取舍。

**推荐理由（按权重）**：

1. **业务逻辑是真正的护城河，UI 不是。** 48.5k 行里 25.4k 是 Android UI，桌面必然重写；而 LLM、同步、Agent、工作流、Codec82 是 3.0 的核心竞争力，且几乎都是纯 JVM。选 CMP 可以让这些逻辑“改一处、两端生效”。
2. **同步协议的一致性可以由编译器保证。** `SyncApi`、`SyncProtocol`、`SyncRepository` 共享后，桌面与 Android 不会出现“字段名不一致/合并规则不同”的隐性 bug。P0 已用最小客户端验证协议可互通。
3. **团队是同语言。** 现状是单人/小团队、快速迭代（v1.6 → v3.0、36 次 DB 迁移）。引入 TS + Kotlin 双栈会显著抬高维护成本。
4. **CMP 在 2026 年已具备生产条件**：1.13 覆盖 Windows 10（x86-64/arm64）；Room KMP 可用；Markdown/LaTeX 有成熟库；内置 Ktor 无额外运行时。
5. **服务端可以同进程。** 桌面既是客户端也是服务端，打包一个进程，不需要额外 Python 运行时；托盘常驻即可为 Android 提供 24/7 同步。

**主要取舍（必须接受）**：

- 桌面端使用 **Kotlin 2.3.x + CMP 1.13**；Android 仍在 Kotlin 1.9.24。v1 不强制 Android 升级，`core` 只使用两版都支持的语法；Android 升级到 2.x 单独立项，避免双线迁移互相阻塞。
- Hilt 仍以 Android 为主，共享层与桌面端不能依赖 Hilt；建议共享层不引入 DI 注解，桌面用 Koin 或手写 DI，Android 保留 Hilt。
- **内联 HTML 原生渲染不达标**（P0 实测）：默认走“受限白名单 + 纯文本降级”，完整 HTML 用 JavaFX WebView/CEF 作为可选模块。
- **中文输入法有条件达标**（P0 实测）：候选窗固定在屏幕右下角、组合态拼音进入 `onValueChange`；需要 `TextFieldState` 复测、输入防抖，并列为 v1 已知风险。
- Compose Desktop 的**自动更新要自研**；托盘、通知、开机自启、文件关联都需要平台适配代码。
- Windows-only 意味着放弃 macOS/Linux 用户；如果后续要回归，需要重新评估 CMP 的 macOS arm64 限制与公证成本。

**改道条件（当前未触发，仅保留触发线）**：

P0 结论为“不达标的只有内联 HTML，且可降级/WebView 兜底”，因此不改道。若后续出现以下任一情况，再评估 Tauri 2：

- 真实笔记中内联 HTML/复杂 CSS 是核心场景，且 CEF 导致体积/启动不可接受；
- IME 候选窗/组合态在真实用户输入法下阻塞基本输入，且无可行修复；
- full scope 下 CMP UI 生产效率显著低于 Web，导致工期失控。

不建议选 Electron：体积最大、内存占用最高，且旧 Web 原型只有 2,950 行，无法抵消“第二套业务逻辑”的成本。若确实要 Web 技术栈，Tauri 2 是更合理的形态。

### 2.4 打包与自动更新（Windows-only）

- **打包**：Compose Desktop Gradle 插件基于 `jpackage`，v1 只产出 **MSI（每用户安装）+ 便携版 zip**；不做 DMG/DEB/AppImage。
- **签名**：Windows 代码签名证书是硬成本（否则 SmartScreen 拦截）；建议在 P4 前完成采购与 CI 签名链路。
- **自动更新**：
  - 复用现有 `UpdateChecker.kt` 的 GitHub/Gitee Release 解析与 Token 逻辑（逻辑可共享，安装动作替换）。
  - 下载 MSI 后 `msiexec /i /qn` 静默升级（每用户安装，避免管理员权限）；或下载新版应用目录后切换启动器。
  - 备选分发：WinGet / Microsoft Store，可降低自研更新器负担。
- **单实例与端口冲突**：桌面同时是客户端和服务端，必须有单实例锁、端口占用检测、优雅退出（关闭窗口最小化到托盘）。
- **托盘与后台**：关闭主窗口不退出进程；托盘菜单提供“打开主界面 / 立即同步 / 服务端状态 / 退出”。开机自启默认关闭，由用户显式开启。

### 2.5 内置云同步服务端方案（已定为 Ktor 同进程优先）

| 方案 | 做法 | 优点 | 缺点 | 结论 |
|---|---|---|---|---|
| A. Python sidecar | PyInstaller 打包 `lingji_sync_server.py`，桌面管理子进程 | 零协议偏差；管理台直接复用 | 多一个运行时；Defender 误报；进程生命周期复杂 | 不作为目标方案 |
| B. Ktor 同进程 | 用 Kotlin/Ktor 重写 4 个 API + 管理台静态页 | 单进程、单安装包；易做托盘/开机自启；可测试 | 需 2–3 周移植 + 一致性测试 | **已定目标方案，前移到 P2** |
| C. 独立部署 | Docker/NAS/VPS 跑 Python 版，桌面只做客户端 | 最稳；适合公网/多设备 | 不满足“桌面自带” | 保留为长期部署形态 |

**决策后的组合**：**B 为主（桌面内置常驻），C 为可选部署形态，A 不再作为 v1 路径。** 服务端 DB 与桌面业务 DB 分离（`sync.db` vs `lingji.db`），避免双重写入与锁竞争。

**内置服务端的默认行为**：

- 随应用启动自动监听 `127.0.0.1:8765`；用户显式开启“允许局域网设备连接”后才监听 `0.0.0.0`，并弹出 Windows 防火墙引导。
- 默认要求访问令牌（首次启动生成并展示，可复制/重置）；不提供账号体系，保持“一个服务端 = 一个人的数据”。
- 托盘常驻；关闭窗口不停止服务；退出应用时优雅关闭 Ktor 与 SQLite。
- 管理台复用 Python 版 HTML（抽为资源），只做必要改造；敏感操作仍需 Token。
- 契约测试以 Python 服务端为黄金实现：同一组请求分别打到 Python 与 Ktor，除 `rev`/时间戳/设备差异外响应一致。

---

## 3. 目标架构

### 3.1 进程与角色

```
┌───────────────────────────── 桌面应用（单 JVM 进程） ─────────────────────────────┐
│  Compose Desktop UI                                                              │
│    ├─ 学科 / 碎片 / 笔记本 / 待办 / 文件夹 / 搜索                                  │
│    ├─ Lingent 对话 / 笔记问答 / Agent 工具审批                                     │
│    └─ 设置 / 模型配置 / 同步 / 服务端管理                                          │
│                                                                                  │
│  本地数据层（Room KMP 或 JDBC DAO）── lingji.db                                   │
│  同步客户端（SyncManager + SyncRepository + SyncApi）                              │
│  内置同步服务端（Ktor，可选启动）── sync.db                                        │
│  平台适配层（路径 / 钥匙串 / 通知 / 托盘 / 文件对话框 / 单实例 / 更新器）             │
└──────────────────────────────────────────────────────────────────────────────────┘
        │ HTTP (v4 协议)                         ▲ HTTP (v4 协议)
        ▼                                        │
   远程同步服务器（Docker/NAS/VPS）          安卓客户端 / 其他桌面
```

- 桌面客户端默认同步到“本机内置服务端”（`127.0.0.1:8765`），也可改为用户填写的远程服务器。
- 内置服务端默认只监听回环地址；用户显式开启“允许局域网设备连接”后才监听 `0.0.0.0:8765`，手机通过局域网扫描或手填 IP + Token 连接。
- 桌面本地 DB 与 `sync.db` 分离；桌面客户端与 Android 走完全相同的 v4 协议。
- 只做 Windows（10 1809+ / 11，x64 优先，ARM64 打包另行评估），不引入 macOS/Linux 的路径、签名、公证分支。

### 3.2 共享 core 的切分

新增一个**纯 JVM 模块** `core`（Kotlin/JVM，不依赖 Android、不依赖 Compose）。v1 由桌面端使用；设计目标是与 Android 共用，Android 接入在 v1 之后单独立项：

```
core/
├── model/           # 从 domain/model 迁入（纯数据类）
├── provider/        # 供应商配置；displayNameRes: Int 改为 displayNameKey: String
├── llm/             # LLMService + strategy + models（零 Android 依赖）
├── sync/            # SyncProtocol、SyncApi、SyncRepository（接口化）
├── codec/           # Codec82
├── mcp/             # MCP 客户端
├── agent/           # SystemPromptBuilder、工具抽象、平台能力接口
└── workflow/        # WorkflowRunner 的纯逻辑部分
```

关键接口（用于解除 Android 耦合）：

```kotlin
interface SyncLocalStore {                  // 取代 SyncRepository 里的 11 个 DAO
    suspend fun collectRows(table: String): List<SyncRow>
    suspend fun upsert(table: String, json: String)
    suspend fun delete(table: String, id: String)
    // ...
}
interface SyncLogger { fun d(tag: String, msg: String) }
interface PostSyncHook { fun afterApply() }  // Android: 重排提醒；桌面: 刷新 UI
interface SecretStore { fun get(key: String): String?; fun set(key: String, value: String) }
interface PlatformPaths { val dataDir: Path; val cacheDir: Path }
```

迁移策略：

1. **先复制、后收敛**：P0 的验证代码不直接延续，P0.5 在 `Desktop-Ling` 工程内按模块建立 `core`，桌面先依赖它跑通。
2. **Android 后接入**：v1 不改 Android 源码。`core` 通过编译与单测保证纯 JVM；Android 接入作为独立后续项（Kotlin 升级 + 依赖改造），不阻塞桌面发布。
3. **禁止分叉**：`core` 是唯一真源，桌面不得私自修改同步/LLM 逻辑；两端只允许扩展平台适配层。Android 未接入期间，任何 `core` 语义变更都必须在桌面契约测试中覆盖，并记录待 Android 对齐项。

### 3.3 建议目录结构

```
I:\LingBook\
├── Andriod-Ling/                 # 现有 Android（保持可独立构建）
├── Desktop-Ling/                 # 新桌面工程
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradle/libs.versions.toml
│   ├── core/                     # 共享 JVM core（Android 也可依赖）
│   │   └── src/main/kotlin/com/lingji/core/...
│   ├── syncServer/               # Ktor 同步服务端（可独立 --serve 运行）
│   │   └── src/main/kotlin/com/lingji/syncserver/...
│   ├── desktopApp/               # Compose Desktop UI
│   │   └── src/main/kotlin/com/lingji/desktop/
│   │       ├── Main.kt
│   │       ├── app/              # 导航、主题、DI、单实例
│   │       ├── ui/               # gallery / subject / notebook / todo / chat / settings
│   │       ├── data/             # Room KMP 或 JDBC DAO、Repository
│   │       ├── sync/             # SyncManager、配置、设备 ID
│   │       └── platform/         # 路径、钥匙串、通知、托盘、对话框、更新器
│   └── packaging/                # 图标、MSI、便携 zip、防火墙脚本、签名配置
└── server/                       # Python v4 参考服务端（仅作黄金实现与独立部署）
```

补充约定：

- 桌面端构建与 Android 完全解耦（独立 Gradle 工程），先保证 Kotlin 2.3.x 下的桌面链路；Android 侧升级作为后续可选项，不在 v1 阻塞项内。
- `core` 在 P0.5 之前以“桌面内复制”的形式存在，P0.5 转为独立模块；`core` 不出现 `android.*` / `dagger.*` / `androidx.compose.*`。

### 3.4 桌面端 UI 方向

- 视觉沿用现有 tokens：`Paper=#FDFBF7`、`Stone800=#292524`、AI 强调色 `Teal600=#0D9488`、衬线标题、8/12/16/24dp 圆角（`ui/theme/Color.kt`、`Shape.kt`）。
- 布局：左侧可折叠导航（文件夹/学科/搜索）+ 中间编辑区 + 右侧可收起 AI 面板；顶部命令栏；底部状态栏。
- 快捷键：`Ctrl+N` 新建、`Ctrl+S` 保存、`Ctrl+F` 搜索、`Ctrl+P` 快速打开、`Ctrl+Enter` 发送、`F11` 专注模式。
- 把 Android 的底部胶囊输入、横滑切页、长按菜单改造成桌面语义：停靠式输入框、分栏、右键菜单、拖拽排序。
- 保留“思考内容完整展示”的产品约定；流式渲染与工具调用状态在桌面用时间线/折叠块呈现。

P0 实测带来的三条 UI 约束：

1. **内联 HTML**：原生渲染器会丢弃 `<kbd>/<mark>/<span style>/<br>/<div>` 等。v1 采用“白名单 + 纯文本降级”，并在笔记里保留原文（编辑态可见）；`<details>` 等复杂块在 P2 评估 JavaFX WebView 只读预览，CEF 仅作最后兜底。
2. **LaTeX**：jlatexmath 渲染质量足够（含中文），但非法公式会静默输出半成品。必须在渲染前做公式校验，非法时回退为代码块并给出提示；行内 `$...$` 需要基于 `MarkdownInlineContent` 做适配（约 3–5 人日）。
3. **中文 IME**：输入与上屏正常，但候选窗由系统绘制、固定在屏幕右下角，CMP 无法定位到光标处。v1 接受该行为并在设置里注明；若体验不可接受，再评估自绘候选栏（成本高，不作为 v1 阻塞）。

---

## 4. 分阶段开发计划

### P0 选型验证（已完成，2026-12-02）

**状态：已完成，决策门通过，不改道。** 完整报告：`desktop-spike/P0-VERIFICATION.md`。

| 验证项 | 结论 | 关键数据 |
|---|---|---|
| Markdown 表格 / GFM | 达标 | 表格、任务列表、删除线、代码块、引用均正确 |
| LaTeX 公式 | 有条件达标 | jlatexmath 渲染质量好（含中文）；非法公式静默输出半成品，需前置校验；行内公式需适配（约 3–5 人日） |
| 原生内联 HTML | 不达标 | `<kbd>/<mark>/<span style>/<br>/<div>` 被剥离；采用白名单降级，复杂块 P2 评估 WebView |
| 中文输入法 | 有条件达标 | `lingji→灵记`、`nihao→你好`、ASCII 混输正常；候选窗固定在屏幕右下角 |
| 10k 笔记列表 | 达标 | 生成 50–54ms；首帧 1.48–1.66s（冷启动）；随机跳转均值 20–22ms；堆约 12.5MB |
| Python v4 协议互通 | 达标 | 15 项用例全部通过（ping/catalog/sync/墓碑/409/reset/401/未知表） |

**环境基线**：Windows 11、JDK 21.0.8、Gradle 8.14.3、Kotlin 2.3.21、CMP 1.13.0、Python 3.13.5。

### P0.5 工程骨架与 core 抽离（约 3 周）

**目标**：把 P0 的验证代码升级为可演进的正式工程，并让同步/LLM 逻辑只有一份。

工作项：

1. 新建 `Desktop-Ling/` 独立 Gradle 工程（`core`、`syncServer`、`desktopApp`、`packaging`），Kotlin 2.3.x + CMP 1.13.x + JDK 21 工具链。
2. 迁入纯 JVM 逻辑：`LLMService` 及 8 家策略、`SyncProtocol`、`SyncApi`、`SyncRepository`（接口化）、`Codec82`、`McpClient`、模型 DTO、`SystemPromptBuilder`。
3. `SyncRepository` 依赖 `SyncLocalStore`；移除 `android.util.Log`、`TodoReminderScheduler` 直依赖，改为 `SyncLogger` / `PostSyncHook`。
4. `ProviderConfig.displayNameRes: Int` → `displayNameKey: String`；Android 映射暂不反向改造（桌面先独立）。
5. 建立约束：`core` 禁止 `android.*` / `dagger.*` / `androidx.compose.*`，CI 静态检查兜底。

**验收**：桌面工程可编译运行；`core` 在 JVM 单测中完成一次对 Python 服务端的 ping/sync；Android 仓库零改动。

### P1 本地数据与编辑全量（约 5 周）

**范围**：离线可完整替代 Android 的“记录 + 整理”，不依赖 AI 与云。

- **应用外壳**：主题 tokens、左侧导航、窗口状态记忆、单实例、基础托盘、全局快捷键。
- **数据库**：按 Android schema v36 一次性建齐 28 张表（新库直接建表，不背迁移链）；Room KMP 优先，若 KSP/JVM 摩擦过大则 JDBC DAO + 显式 SQL，实体与 JSON 结构保持一致。
- **学科与内容**：碎片 / 笔记本 / 待办三模式；嵌套文件夹、排序、解散；笔记本多页面、撤销（`note_revisions`）、页面索引。
- **编辑体验**：Markdown 双栏/单栏、GFM、图片插入（文件/粘贴/拖拽，Base64 data URI）、LaTeX（含校验与降级）、内联 HTML 白名单降级、目录、自动保存。
- **待办**：重复规则、清单、提醒时间、自动排序（提醒的系统投递在 P4）。
- **搜索**：全文搜索 + 语义索引（复用 `IndexService` 思路，嵌入服务接口化）；10k 笔记下搜索与滚动达标。
- **导入导出**：`.ling`（LING82/LING64）、纯 JSON、PDF 转笔记、PDF 导出；与 Android 双向兼容。
- **设置与模型**：8 家供应商、思考档位、连接测试、余额查询、模型目录缓存。

**验收**：打开 Android 导出的全部三种类型 `.ling` 无内容损失；10k 笔记下列表/搜索/编辑可用；断网全功能可用（除 AI/同步）。

### P2 同步客户端 + 内置 Ktor 服务端（约 4 周，本阶段末形成双端闭环）

**目标**：桌面既当客户端又当宿主，Android 3.0 可连桌面完成同步。

- **同步客户端**：11 张表接入 `SyncLocalStore`；三分类开关（笔记/模型/令牌）、设备 ID、服务器配置、局域网扫描、立即同步、覆盖/恢复、错误与重试、水位线持久化。
- **Ktor 服务端**：`/api/ping`、`/api/model_catalog`、`/api/sync`、`/api/sync/reset`、`/admin`、`/api/admin/*`；SQLite（JDBC）实现 `entities/tombstones/meta/change_log/model_catalog`；LWW、墓碑、rev、409、64MB 上限、可选 Bearer Token。
- **宿主能力**：随应用启动、回环监听；显式开启局域网 + 防火墙引导；端口冲突检测与改端口；托盘状态；备份/恢复；日志。
- **管理台**：复用 Python 版 HTML 资源，做最小改造。
- **契约测试**：Python 为黄金实现，逐条比对 Ktor 响应（忽略 `rev`/时间戳/设备差异）。

**验收**：Android 3.0 真机经局域网同步到桌面；两轮无变更 `rev` 不增长；墓碑删除、覆盖恢复、断网重连、服务端重启均正确；旧 v4 客户端可用。

### P3 AI 主链路与 Agent 全量工具（约 8–10 周）

- **3a 碎片 AI（约 2 周）**：合并、重构、学习计划、回退；思考内容完整展示；8 家供应商与 `/responses` 兼容。
- **3b 对话与问答（约 2 周）**：Lingent 首页对话、流式、停止/重试/编辑、图片附件、当前页/整本笔记问答、消息持久化。
- **3c Agent 运行时（约 3–4 周）**：13 类约 57 个工具全部注册；桌面等价实现（文件、剪贴板、窗口、提醒、搜索、记忆、日记、习惯、工作流等）；工具审批 UI、执行时间线、取消与失败恢复；手机操控类工具标记为不可用并明确提示。
- **3d MCP（约 1 周）**：复用 `McpClient`，Streamable HTTP，工具并入助理，配置持久化。
- **3e 辅助模型**：子代理/辅助模型、目录热更新（按 3.0 现状对齐）。

**验收**：对话可创建/修改/删除笔记与待办；工具失败可恢复；取消后不执行后续工具；长对话与长工具链不丢上下文；思考内容不被隐藏。

### P4 Android 3.0 剩余能力对齐（约 6–8 周）

- **记忆体系**：`agent_memories`、日记与修订、习惯与审计、印象、档案线索、主动消息候选。
- **灵记想说（dream）**：停笔整理、每日深度整理、闲聊/紧急主动消息、免打扰；桌面以托盘通知 + 应用内卡片呈现。
- **工作流**：Markdown 节点图编辑、运行、运行历史、节点跳转；手机专属节点不可用。
- **通知与后台**：Windows Toast、待办提醒、开机自启、最小化到托盘、专注模式。
- **首页聚合**：卡片列表、聚合页、首页模式切换。
- **能力对照矩阵**：逐项标注“对齐 / 桌面等价 / 不适用（N/A）”；手机操控/无障碍/灵动岛明确为 N/A，需用户书面确认。

**验收**：3.0 功能矩阵中除 N/A 项外全部可用；跨端同步范围与 v4 白名单一致（新增同步表需 v5，另立决策）。

### P5 发布工程与稳定化（约 3–4 周）

- jpackage 产出 **MSI（每用户）+ 便携 zip**；卸载干净、无管理员权限。
- Windows 代码签名；自动更新（GitHub/Gitee Release 解析复用，下载校验 + 静默安装 + 失败回滚）。
- 首启向导：导入方式（同步/`.ling`/PDF）、模型配置、是否启用本机服务端与局域网。
- 日志、崩溃转储、诊断导出、隐私说明（API Key/Token 本地存储、导出文件不加密）。
- 性能与可访问性回归；公测发布与回滚预案。

**验收**：干净 Windows 10/11 一键安装；上一版静默升级成功且可回滚；无杀软误报；10k 笔记冷启动与滚动无回退。

---

## 5. 里程碑与估算

| 阶段 | 时长（单人） | 累计 | 可交付 |
|---|---:|---:|---|
| P0 选型验证 | 2 周（**已完成**） | 2 周 | 验证报告 + 可运行原型，决策门通过 |
| P0.5 工程骨架与 core | 3 周 | 5 周 | 正式工程；core 与 Python 服务端跑通 |
| P1 本地数据与编辑全量 | 5 周 | 10 周 | 离线完整可用：三模式/编辑/搜索/导入导出 |
| P2 同步客户端 + 内置 Ktor 服务端 | 4 周 | 14 周 | **双端闭环**：Android 3.0 ↔ 桌面宿主 |
| P3 AI 主链路与 Agent 全量 | 8–10 周 | 22–24 周 | AI 整理/对话/57 工具/MCP |
| P4 3.0 剩余能力对齐 | 6–8 周 | 28–32 周 | 记忆/日记/习惯/dream/工作流/通知 |
| P5 发布工程与稳定化 | 3–4 周 | 31–36 周 | 签名 MSI + 自动更新 + 公测 |

结论口径：

- **总量 31–36 人周（约 8–9 个月）**，与“30–40 人周”的区间一致；若 P3/P4 出现协议 v5 或 WebView 兜底，取上限 40 周。
- **第 10 周**：本地编辑 + 导入导出可用，可开始自用；**第 14 周**：同步与内置服务端闭环，可替代 Android 日常记录。
- 估算前提：单人全职、复用现有设计、不做像素级 1:1 UI 复刻、不含多租户账号体系与 macOS/Linux。
- 若并行投入第二名工程师，P3 与 P4 的 AI/平台工作可压缩约 20–30%，但 P0.5–P2 的串行依赖不变。

---

## 6. 风险登记

| # | 风险 | 概率 | 影响 | 缓解 |
|---|---|---|---|---|
| 1 | **full scope 范围蔓延**：57 个 Agent 工具、记忆/dream/工作流逐项对齐，单项都不大但总数压垮排期 | 高 | 高 | 以“能力对照矩阵”逐项验收；手机操控类提前定 N/A；P3/P4 内部再拆子里程碑，每 2 周可演示 |
| 2 | Kotlin 1.9（Android）→ 2.3.x（桌面）双版本长期并存 | 高 | 中 | 桌面独立工程先跑通；`core` 只用两版都支持的语法；Android 升级单独立项，不阻塞 v1 |
| 3 | 核心层抽离破坏 Android 稳定性 | 中 | 高 | P0.5 只做“桌面复制 → core”，Android 接入延后；迁移时跑现有 44 个单测与小步提交 |
| 4 | 中文 IME 候选窗固定在屏幕右下角，长文输入体验受损 | 高 | 中 | 已实测可用；设置中注明；收集反馈后再评估自绘候选栏（不作为 v1 阻塞） |
| 5 | 内联 HTML 保真不足导致旧笔记显示退化 | 高 | 中 | 白名单 + 纯文本降级 + 编辑态保留原文；P2 评估 JavaFX WebView 只读预览；CEF 仅最后兜底 |
| 6 | LaTeX 非法公式静默输出半成品 | 中 | 低 | 渲染前校验，失败回退代码块并提示；行内公式适配单独排期 |
| 7 | 同步协议漂移/数据丢失 | 中 | 严重 | 共享 `core`；Python 黄金实现契约测试；墓碑与备份；覆盖前二次确认；v5 变更必须双端同步发版 |
| 8 | API Key / Token 明文同步 | 高 | 高 | 桌面默认关闭“同步模型/令牌”；Windows DPAPI/凭据管理器保存；文档明示风险 |
| 9 | 内置服务端无 TLS/无账号 | 中 | 高 | 默认仅回环监听；局域网需显式开启 + 强 Token；公网必须反代 TLS；v1 单租户 |
| 10 | 自研自动更新 + 代码签名链路 | 中 | 中 | P4 前完成证书采购与 CI 签名；每用户 MSI；失败回滚；WinGet/Store 备选 |
| 11 | 托盘/通知/开机自启/防火墙在 Windows 版本间差异 | 中 | 低 | 只支持 Win10 1809+/Win11；平台适配层集中封装；发布前多版本冒烟 |
| 12 | 大图片 Base64 导致同步体过大 | 中 | 中 | 64MB 上限；插入时压缩；v5 考虑外置文件或对象存储 |
| 13 | 无 CI，回归靠手工 | 高 | 中 | P0.5 起为 `core` 与契约测试建 CI；再加桌面构建与冒烟 |
| 14 | 文档过期误导后续开发（根 `AGENTS.md` 仍写 D:/ 与旧结构） | 高 | 低 | 开工前更新根文档，补充 `Desktop-Ling/` 与 P0 结论 |

---

## 7. 关键问题状态

**已拍板（2026-12-02，作为 v2 基准，不再重开）：**

1. **技术栈**：Compose Multiplatform（Kotlin/JVM），共享 JVM `core`。
2. **目标系统**：Windows 先行且 v1 仅 Windows（Win10 1809+/Win11，x64 优先）。
3. **服务端形态**：桌面内置常驻、Ktor 同进程为主；Python 版保留为参考实现与独立部署形态。
4. **v1 范围**：一次性对齐 Android 3.0 全部能力，按 31–36 人周排期；手机操控类做 N/A 标注。

**仍需拍板（不阻塞 P0.5/P1，但需在 P2 前定）：**

5. **账号体系**：v1 保持“一个服务端 = 一个人的数据 + 共享 Token”，还是必须多用户注册/多空间隔离？若要做公网 SaaS，需要单独的账号、配额、计费与合规设计。
6. **跨端数据范围**：只同步 v4 的 11 张表，还是把记忆、日记修订、习惯、工作流、MCP 配置、`settings` 也纳入（需要协议 v5 + Android 升级）？
7. **敏感数据策略**：API Key 与 GitHub/Gitee Token 是否继续同步到服务端？桌面默认“仅本机凭据管理器保存”是否可接受？公网部署是否要求服务端加密存储？
8. **手机操控类能力的桌面语义**：确认全部标记 N/A，还是要求做桌面自动化（高风险、需单独产品决策）？
9. **发布渠道**：是否购买 Windows 代码签名证书？自动更新走 GitHub/Gitee Releases，还是评估 WinGet/Microsoft Store 以降低自建更新器成本？

---

## 8. 证据索引

### 8.1 P0 选型验证（2026-12-02）

| 结论 | 证据 |
|---|---|
| 四项验证汇总与判定 | `desktop-spike/P0-VERIFICATION.md` |
| Markdown / GFM 渲染 | `desktop-spike/evidence/markdown.png`、`markdown-inline-html.png` |
| LaTeX 渲染（含中文、非法公式） | `desktop-spike/evidence/latex.png`、`latex-cjk-error.png` |
| 原生内联 HTML vs JEditorPane 对照 | `desktop-spike/evidence/html.png` |
| 10k 列表性能（3 次） | `desktop-spike/evidence/perf-10k.json`、`perf-10k-run2.json`、`perf-10k-run3.json`、`perf-10k.png` |
| 中文输入法组合态/候选/上屏 | `desktop-spike/evidence/ime/ime-result.txt`、`ime-0..5*.png`、`switch-ime.ps1` |
| Python v4 协议互通 15 步 | `desktop-spike/evidence/sync-interop.json` |
| 验证工程与环境 | `desktop-spike/build.gradle.kts`、`settings.gradle.kts`、`src/main/kotlin/spike/` |

### 8.2 仓库现状
| Android 实际规模 286 文件 / 48,503 行 | `Andriod-Ling/app/src/main/java` 统计 |
| UI 25,441 行、112 处 Android import | `ui/` 目录统计 |
| 数据库 v36、28 张表、35 个迁移 | `data/db/LingjiDatabase.kt`、`data/db/entities/` |
| 三种学科类型 | `domain/model/Models.kt` `SubjectType` |
| LLMService 零 Android 依赖 | `data/remote/LLMService.kt` imports |
| 同步协议与版本规则 | `data/sync/SyncProtocol.kt`、`server/lingji_sync_server.py` 头部 |
| 11 张同步表与三分类 | `data/sync/SyncRepository.kt` 948–953 行；`SyncConfigStore.kt` |
| LWW/墓碑/rev/水位线 | `server/lingji_sync_server.py` 62–80 行；`SyncRepository.kt` 注释 |
| 服务端单文件 1,621 行、管理台 | `server/lingji_sync_server.py`（999 行起） |
| 服务端可选 Token、无账号、HTTP | 服务端 1413–1416 行；`SyncConfig.baseUrl = http://...` |
| 64MB 请求上限 | 服务端 `MAX_BODY_BYTES` |
| 不同步的数据范围 | `SyncRepository` 表常量；README「同步规则」 |
| 模型目录下发 | `ModelCatalogRepository.kt`、服务端 `model_catalog` |
| 旧 Web 原型 2,950 行 | `-Ling-main/` 统计 |
| 主题色与视觉 tokens | `ui/theme/Color.kt`、`Theme.kt` |
| 鼠标/折叠屏适配已有基础 | `ArrowKeyCursorBehavior.kt`、`MouseWheelPaging.kt`、`docs/landscape-image-mouse-foldable-research.md` |
| 根 AGENTS.md 过期 | 根 `AGENTS.md` 与 `Andriod-Ling/` 实际结构对比 |
