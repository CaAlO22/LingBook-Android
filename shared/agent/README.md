# 共享 Agent 内核

[文档索引](../../docs/README.md) · [架构](../../docs/architecture/README.md) · [源码](src/main/kotlin/com/lingji/agent/)

Android 和桌面端通过各自的 Gradle 源码目录编译这份 Kotlin 代码。这里不依赖 Android 或 Compose，也不单独发布构建产物。

- 包根：`com.lingji.agent`
- 源码：`shared/agent/src/main/kotlin/com/lingji/agent`
- 语言级别：Kotlin 1.9 可编译（Android 端 Kotlin 1.9.24，桌面端 2.3.21）。
  因此共享层避免使用高版本特有的 API；接口方法的默认参数**不要**在“以接口类型接收”的调用点依赖。

## 模块内容

| 包 | 职责 |
| --- | --- |
| `model` | `Workflow / WorkflowNode / WorkflowRun / WorkflowRunMessage` 纯数据模型 |
| `port` | 全部平台边界接口：`DeviceProfile`、`ToolProvider`、`WorkflowStore`、`WorkflowRunStore`、`RunLogSink`、`RunStatusSink`、`WorkflowLauncher`、`SettingsSource`、`AgentLlm`、`NoticeSink`、`PromptContext`、`AgentDependencies` |
| `prompt` | `SystemPromptBuilder`（GLOBAL / SINGLE_NOTE 两种作用域）、`PromptHabit` |
| `workflow` | 工作流 Markdown 四字段协议（`WorkflowMarkdown`）、节点控制工具（`NodeControlTools`）、工作流 CRUD/运行工具（`WorkflowTools`）、`WorkflowRunner` |
| `loop` | `AgentLoop` + `AgentRunConfig` / `AgentCallbacks`、评审（`AgentLoopAssessor`）、`SubagentTool`、工具图片注入 |
| `conversation` | 会话消息树规则：`ChatContextPolicy`（落库行 → 上下文角色、分支与 leaf 归属）、`ChatAnswerVersions`（同轮多版本归组）、`ChatInterruption`（流式中断时半截正文的中断标记，落库即进上下文） |
| `computeruse` | 跨端点击体系：`ClickTool` / `PreClickTool` + `PointerDevice` 平台适配接口 |
| `llm` | OpenAI 兼容的 Chat 数据模型、`Sanitize` 输出净化 |
| `tool` | `Tool` 协议与 schema DSL、统一错误码，以及跨端共用的文件夹解析 `FolderTreeSupport` |
| `image` | `ImageStore` / `InMemoryImageStore`（会话图片，编号引用） |

## 接入方式

### Android（`android/app/build.gradle.kts`）

```kotlin
android {
    sourceSets {
        getByName("main") {
            // 跨端共享 agent 内核（纯 Kotlin/JVM），见 shared/agent/README.md
            java.srcDir("../../shared/agent/src/main/kotlin")
        }
    }
}
```

### 桌面（`shared/core/build.gradle.kts`）

```kotlin
kotlin {
    sourceSets {
        main { kotlin.srcDir("../agent/src/main/kotlin") }
    }
}
```

桌面端 `shared/core` 模块的 `verifyCorePurity` 任务禁止 `android.*` / `dagger.*` / `androidx.compose.*`
导入，共享层加入后依然满足该约束。

## 两端差异如何表达

共享内核不写 `if (isAndroid)`。所有平台差异集中在两类扩展点：

1. **端口实现**：`AgentLlm`（模型调用、是否保留 reasoning、是否支持视觉）、`ToolProvider`
   （可用工具与执行）、`WorkflowStore` / `WorkflowRunStore`（Room / SQLite）、
   `WorkflowLauncher`（启动一次运行）、`RunStatusSink`（通知栏 / 无操作）、`NoticeSink`、
   `SettingsSource`、`ImageStore`。
2. **`DeviceProfile`**：承载提示词中的设备差异。Android 传入“手机”档案
   （`agentName=手机操作`、`deviceLabel=手机`、手机 persona/rules/visual rules/node rules，
   以及 `prepare()` 检查无障碍/UIA 可用性）；桌面传入“电脑”档案（`prepare()` 恒返回
   `null`，工作流标题为“已保存的电脑操控工作流”）。共享的 `SystemPromptBuilder` 直接拼装
   `DeviceProfile` 的文本，保证 Android 侧提示词逐字不变。

Android 的两种运行配置如下。桌面端的工作流开关和迭代上限由 [DesktopAgentRuntime](../core/src/main/kotlin/com/lingji/core/agent/desktop/DesktopAgentRuntime.kt) 设置。

| 场景 | maxIterations / maxTotal | 工具集 | 图片 | 工作流提示词 |
| --- | --- | --- | --- | --- |
| 单笔记（原 `AgentService`） | 20 / 60 | 单笔记作用域 | 否 | **不注入**（`includeWorkflowPrompt=false`） |
| 主页/设备（原 `HomeAgentService`） | 30 / 80 | 全量含工作流 | 是（`supportsVision`） | 注入 |

> 单笔记场景不再注入工作流清单：该作用域没有 `run_workflow` 工具，注入会让模型看到
> 无法执行的能力。工作流属于“设备操控”能力，绑定笔记时不应出现。

## 桌面工具映射

桌面端（`desktop`）复用同一 `Tool` 协议与 `SystemPromptBuilder`，工具名、参数 schema、
返回 JSON 与手机端一致；差异只在实现层（`shared/core/src/main/kotlin/com/lingji/core/agent/windows`）。

| 工具 | 手机端 | 桌面端实现 | 同名同参 |
| --- | --- | --- | --- |
| `open_app` | PackageManager 启动应用 | URL → Chrome（`--force-renderer-accessibility`，页面文本进入 UIA）；应用名 → `cmd /c start` | 是（`app`） |
| `dial` | 打开拨号盘填号 | `tel:` 交给系统处理器；**无处理器时不注册** | 条件注册 |
| `share_text` | 系统分享面板 | Windows 无系统分享面板，**不注册** | — |
| `open_settings` | 登记“前往设置”按钮 | 直接打开 `ms-settings:`（枚举名一致） | 是（`page`） |
| `get_screen` | 无障碍树遍历 | UIA `AutomationElement.FindAll`，前台窗口；元素 ≤80 / 文本 ≤60 行 / 摘要 ≤6000 字 | 是（`element_count` + `screen`） |
| `click` | 节点点击 / 坐标点击 | 编号 → 元素中心 SendInput 点击；坐标 → 截图像素换算后命中 UIA 节点则吸附到中心；返回页面标题/进程/关键文本 | 是（`index` / `x,y`） |
| `pre_click` | 预检点击位置（不点击） | 当前窗口标记图 + 命中节点；不带坐标时回放上次 click 前的画面与落点 | 是（`x,y` 可选） |
| `type_text` | `ACTION_SET_TEXT` | 剪贴板 + `Ctrl+A/Ctrl+V`（中文可用） | 是（`text`） |
| `swipe` | 手势滑动 | `up/down` → 滚轮；`left/right` 与坐标 → 拖拽 | 是（方向/坐标/`duration_ms`） |
| `global_action` | 系统返回/主页/任务/通知 | back→Alt+Left，home→Win+D，recents→Alt+Tab，notifications→Win+N | 是（枚举相同） |
| `screenshot` | MediaProjection 截屏 | Robot 截**前台窗口**并压到短边 720px | 是（`wait_ms`，`image_number` 等字段） |

桌面闭环另注册同 schema 的笔记工具：`list_subjects`、`list_folders`、`create_subject`、`create_page`、
`list_pages`、`get_page`、`get_aggregated_note`、`move_subject_to_folder`、`move_folder_to_folder`
（实现为桌面 SQLite；TODO 类型暂不支持创建）。schema 一致性由
`shared/core/src/test/.../WindowsToolSchemaTest.kt` 回归。

### 文件夹（笔记分组）

`folders` 是两端的一等业务实体（`id / name / parentId / orderIndex`，支持嵌套），但 agent 侧曾经
完全不暴露它：`list_subjects` 只吐扁平列表，也没有任何文件夹工具，用户问「X 文件夹里有什么」必然答不出。
现在的口径：

- `list_folders`（两端同名同参，零必填参数）返回深度优先的层级表：`id / name / path / parent_id`
  （顶层不带）`/ note_count / subfolder_count / depth`。
- `list_subjects` 与 `get_subject` 在笔记有归属时额外返回 `folder_id / folder_name`。
- 悬空引用（`folderId` / `parentId` 指向已删除的文件夹）一律回落成「无归属 / 顶层」，
  与 `SubjectUiState.homeItems` 的展示口径一致，避免 agent 报出用户点不到的层级。
- 全局作用域的提示词会点一句「用户说的文件夹是应用内分组，先 `list_folders` 再按 `folder_id` 对齐」；
  单笔记作用域不注入这句（那里没有 `list_folders`）。
- 层级、路径、计数的算法只在 `FolderTreeSupport` 一处，两端调用同一份代码，返回体可逐字节对齐
  （Android `AgentFolderVisibilityTest` 与桌面 `DesktopFolderVisibilityTest` 用同一组数据互为 golden）。
- 移动是 agent 能做的唯一结构改动：`move_subject_to_folder`（笔记进文件夹 / 移回根目录）与
  `move_folder_to_folder`（改父级 / 移回顶层）。新建 / 重命名 / 删除文件夹仍只在界面里。
- 移动的规则与返回体只在 `MoveSupport` 一处：目标 id 为空串等价于不传（回根目录 / 顶层），
  目标不存在、移进自己、移进自己的子孙（成环）都在写库之前返回 `OBJECT_NOT_FOUND` /
  `INVALID_PARAMETER`，绝不静默 no-op（安卓仓储层的 `moveFolderToFolder` 原本对成环只是 `return`）。
  成功返回 `{success, subject_id|folder_id, location, [folder_id|parent_id]}`，`location` 是可读路径。
- 移动只改 `folderId` / `parentId` / `orderIndex` 与 `updatedAt`，行不删不建，所以云同步按
  `updatedAt` 上推 upsert 即可，**不写墓碑**（墓碑只代表删除）；正文与图片资产不受影响。
- 落点序号两端都是「容器内 `MAX(orderIndex) + 1`」（移动行自身先改了归属，会被数进去一次，与安卓
  `nextOrderIndex` 同口径）。但**展示方向不一致是历史遗留**：安卓首页 `sortedByDescending { orderIndex }`
  （`SubjectUiState.kt`）显示在最前，桌面读库是 `ORDER BY orderIndex` 升序显示在最后。
  因此工具描述里不承诺「排到最前」，只说改归属与排序；真要统一，得先统一两端的排序方向。

### 读取类工具的图片（多模态）

笔记正文里的图片一直是内联 `![alt](data:image/...;base64,...)`，但 `get_page` /
`get_aggregated_note` 过去走 `stripDataImages`，模型只看到「[图片1]」这种文字，永远看不到像素。
现在的口径（`shared/agent/tool/NoteImageSupport.kt`，两端共用）：

- 图片按出现顺序整张存入对话 `ImageStore`，正文替换成 `[图片#编号]`，编号写进返回体的
  `image_numbers`（+ 超量时的 `image_omitted`），由 `AgentLoop` 的 `ToolImageInjection`
  在这一批 tool 消息之后追加成多模态 user 消息。
- 单次结果最多注入 `MAX_IMAGES_PER_RESULT = 4` 张；超出的整张不注入、正文标
  `[图片N·未注入]` 并计入 `image_omitted`——**永远不会出现截断的图片数据**（一张要么完整、要么不给）。
- 模型/通道不支持视觉时（`AgentLlm.supportsVision() == false`）不再注入 image part，
  改由 `ToolImageInjection.appendUnsupportedNote` 追加一条「工具附图说明：……未附加图片内容」，
  模型知道这里有图但没看到，不会编造图片内容。用户自己发图的降级仍走 `config.imageInput` 那条分支。
- `load_workflow` 同理：节点图示先经 `WorkflowAssetStore.read` 把 `lingji://img/...` 资产引用还原成
  完整 data URI（读不到就标 `〔图示N·未附图〕`），再入册；旧内联 data URI 直接复用。
- 搜索类工具（`search_pages` / `search_notes` 摘要）仍然只给文字：一次搜索可能命中十几页，
  逐页附图会把上下文挤爆，需要看图时让模型对具体页面调 `get_page`。

## 工作流协议

节点 Markdown 由四字段组成（`WorkflowMarkdown.FIELDS`）：

```
## 目标
## 操作
## 完成条件
## 失败处理
```

`## 操作` 中每行一个工具调用，格式 `工具(参数=值; 参数=值)`，目标以 `END`/`结束` 表示终止。
`validate()` 对工具名与参数做静态校验（按 `WorkflowAgents.known`）。

## 验证

修改共享层后，按[双端构建与回归](../../docs/development/README.md)运行 Android 单测、桌面完整构建与核心依赖检查。涉及设备工具时，使用独立目录进行[桌面工具验证](../../docs/development/README.md#桌面-agent)，不要将私人数据或测试截图提交到仓库。
