# 架构与代码导航

[文档索引](../README.md) · [构建与测试](../development/README.md) · [同步协议 v7](agent-coordination.md)

手机端和桌面端各自保存数据，也可以连接同一个同步服务。它们直接编译同一份 Agent 源码。仓库根目录没有 Gradle 工程。

```text
android/app ────────────────────────► shared/agent
desktop/desktopApp ─► shared/core ──► shared/agent
                   └► desktop/syncServer

Android 与桌面同步客户端 ── HTTP ──► Python 服务或桌面内嵌 Ktor 服务
```

| 边界 | 实现与约束 |
| --- | --- |
| [shared/agent](../../shared/agent/README.md) | 纯 Kotlin 源码。包含对话分支、提示词、Agent 循环、工具协议、工作流和平台接口。两端各自注入模型、存储和设备实现 |
| [shared/core](../../shared/core/build.gradle.kts) | [桌面 Gradle 工程](../../desktop/settings.gradle.kts)的 `:core`。提供 JVM 模型请求、同步、编解码和 Windows 工具，含 AWT 和 PowerShell。`verifyCorePurity` 检查 Android、Dagger 和 Compose 依赖 |
| [独立 Python 服务](../../server/README.md) | 可供多端访问，提供管理页和可维护的模型目录 |
| [内嵌 Ktor 服务](../../desktop/syncServer/src/main/kotlin/com/lingji/syncserver/) | 默认只监听回环地址，可在云同步页改为 `0.0.0.0`、改端口并设置令牌，生命周期跟随桌面程序。客户端笔记库与服务端同步库分别存储 |

## Android

以下短路径相对 [com.lingji.app](../../android/app/src/main/java/com/lingji/app/)。依赖和 SDK 见[构建配置](../../android/app/build.gradle.kts)。

| 要追踪的行为 | 从哪里开始 |
| --- | --- |
| 启动与分享 | [Manifest](../../android/app/src/main/AndroidManifest.xml) → `MainActivity.kt` → `ui/navigation/LingjiNavigation.kt`。分享入口还要检查 `SubjectViewModel.importSharedContent` 的冷启动和热启动路径 |
| 首页与笔记类型 | `ui/screens/SubjectGalleryScreen.kt` 组织 Lingent、卡片列表、聚合页。`domain/model/Models.kt` 定义 `FRAGMENT`、`NOTEBOOK` 和 `TODO` |
| 未收录碎片 | `ui/chat/HomeChatSheet.kt` → `SubjectViewModel` → `HomeFragmentDao`。`domain/model/HomeFragmentPlan.kt` 将分类建议映射回提交快照，用户确认后逐条事务写入 |
| 会话与笔记修改 | `ui/chat/LingentPage.kt`、`ui/viewmodel/SubjectViewModel.kt`、`data/repository/SubjectRepository.kt`。分支和撤销需要区分当前会话、笔记和一轮操作的范围 |
| Room 与迁移 | [LingjiDatabase.kt](../../android/app/src/main/java/com/lingji/app/data/db/LingjiDatabase.kt) 和 [AppModule.kt](../../android/app/src/main/java/com/lingji/app/di/AppModule.kt)。改表时检查 DAO、迁移注册、导入导出与同步映射 |
| 模型与工具 | `domain/provider/`、`data/remote/strategy/`、`data/remote/LLMService.kt` 和 `domain/tool/`。见[供应商指南](../development/providers.md) |
| 主动任务 | `domain/dream/` 提供素材与提示词，`data/dream/` 处理调度、执行、投递，`data/sync/` 负责交接 |
| 导入导出 | `data/file/FileManager.kt` 与 `util/Codec82.kt`。单篇写入 `LING64GZ:`，读取兼容 `LING82GZ:` 和 JSON。复制导入检查索引等内部 ID |

**三种记录各自独立。** 首页未收录碎片按行 ID 写入 `home_fragments`，只存本机。笔记内碎片通过 `FragmentDao` 写入 `fragments`，随笔记同步。会话操作走 `HomeChatDao`。归档时若原文或目标已变，或者写入失败，保留首页记录。对应场景见[碎片回归清单](../../NEXT.md)。

## 桌面端

界面和存储入口在 [com.lingji.desktop](../../desktop/desktopApp/src/main/kotlin/com/lingji/desktop/)。[Main.kt](../../desktop/desktopApp/src/main/kotlin/com/lingji/desktop/Main.kt) 解析命令行，打开 `lingji.db`，组装仓库、同步与内嵌服务。

| 要追踪的行为 | 从哪里开始 |
| --- | --- |
| 路由与笔记库 | `ui/LibraryApp.kt` 路由。`LibraryScreen.kt`、`LibraryView.kt` 负责分类、嵌套文件夹、全文筛选和布局。`DeskComponents.kt` 负责主题控件和图标，快速输入和待办沿用独立 IME helper |
| 编辑和保存 | `EditorScreen.kt` 管理 Markdown、碎片、预览与 AI 侧栏。`ImageSourceDisplay.kt` 只折叠显示图片数据。`LibraryStore.kt` 串行提交快照，正文防抖 450 ms，切页、返回和退出时立即保存。`LibraryRepository.saveEdits` 在同一事务写入变更和删除墓碑，保存失败保留编辑器 |
| 页面与索引 | `IndexDialog.kt`、`PageLookup.kt` 处理书内搜索与索引。改标题或正文会使索引失效。切页与离开时清理笔记问答上下文。`StudyPlanDialog.kt` 在确认后保存学习计划 |
| 文件和 PDF | `data/io/LibraryIo.kt` 建立独立副本并重建关联 ID。`NotebookPdf.kt` 使用 PDFBox，纯扫描页回退到图像，导出嵌入 Windows 本机中文字体，用完成的临时文件替换目标 |
| 待办与提醒 | `TodoSchedule.kt` 复用共享重复周期。`ReminderHost.kt` 在进程运行时检查整单与单项提醒。`TodoRows.kt` 拖动结束后持久化排序 |

[桌面 Agent 适配](../../shared/core/src/main/kotlin/com/lingji/core/agent/)中，`desktop/DesktopAgentRuntime.kt` 组装运行环境，`desktop/DesktopNoteTools.kt` 定义笔记工具，`data/repository/LibraryNoteStore.kt` 将桌面 SQLite 库接到 `DesktopNoteStore`。文件夹层级与移动、页面定位、正文图片注入复用共享层的 `FolderTreeSupport`、`MoveSupport`、`PageLocatorSupport`、`NoteImageSupport`。

`windows/WindowsExecutor.kt` 负责窗口和 UIA 快照、截图及输入，`WindowsTools.kt` 对齐手机工具参数。[PowerShell 脚本](../../shared/core/src/main/resources/com/lingji/core/agent/windows/)保留 ASCII 源文件，运行时写出 UTF-8 BOM。协议差异及 `dial`、`share_text` 的限制见[工具映射](../../shared/agent/README.md)。`WindowsToolSchemaTest` 验证两端对齐，桌面 `ui/AgentTaskAutomation.kt` 负责端到端取证。

## 同步与主动任务

普通记录按修改时间合并，删除写入墓碑。客户端按服务端 `rev` 增量拉取，用分类水位线避免把刚接收的变更重复上传。主动任务的租约、任务序号和进度由服务端单独维护。桌面可以同步结果，调度目前由 Android 承担。

同步数据结构变更要同时核对 [Android](../../android/app/src/main/java/com/lingji/app/data/sync/SyncProtocol.kt)、[桌面客户端](../../shared/core/src/main/kotlin/com/lingji/core/sync/SyncProtocol.kt)、[Ktor](../../desktop/syncServer/src/main/kotlin/com/lingji/syncserver/SyncContract.kt) 和 [Python](../../server/lingji_sync_server.py) 的 `SCHEMA_VERSION`。新增或删除同步表、改变字段语义时同步升级协议并验证兼容行为。Room 版本独立维护。

[执行权和提交条件](agent-coordination.md) · [协议回归](../development/sync.md) · [升级与备份](../../server/README.md#备份与恢复)
