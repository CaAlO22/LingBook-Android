# shared/agent — 跨端共享的 Agent 内核

纯 Kotlin/JVM（无 Android、无 Compose 依赖）的单一真源模块，被 `android` 与
`desktop` 通过 **源码目录（source dir）** 方式复用，不复制代码、不发布构建产物。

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

两种运行配置：

| 场景 | maxIterations / maxTotal | 工具集 | 图片 | 工作流提示词 |
| --- | --- | --- | --- | --- |
| 单笔记（原 `AgentService`） | 20 / 60 | 单笔记作用域 | 否 | **不注入**（`includeWorkflowPrompt=false`） |
| 主页/设备（原 `HomeAgentService`） | 30 / 80 | 全量含工作流 | 是（`supportsVision`） | 注入 |

> 单笔记场景不再注入工作流清单：该作用域没有 `run_workflow` 工具，注入会让模型看到
> 无法执行的能力。工作流属于“设备操控”能力，绑定笔记时不应出现。

## 桌面工具映射（M-C）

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

桌面闭环另注册四个同 schema 的笔记工具：`list_subjects`、`list_folders`、`create_subject`、`create_page`
（实现为桌面 SQLite；TODO 类型暂不支持）。schema 一致性由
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
- 只做读取：新建 / 移动 / 删除文件夹仍只在界面里，`create_subject` 不会把笔记放进文件夹。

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

## 证据与验证

- 桌面构建：`cd desktop && ./gradlew build`（含 core 纯净度校验）。
- Android 编译：`cd android && ./gradlew :app:compileDebugKotlin`。
- 证据目录约定：仓库外 `I:/LingBook/desktop-spike/evidence/<里程碑>/`，每次验证新建目录，不覆盖旧证据。
