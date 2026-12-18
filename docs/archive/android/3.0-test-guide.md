# LingBook 3.0 新特性测试指南（面向 Agent）

本文档供后续 agent 对 LingBook 3.0 的新能力做端到端测试。开发分支为 `LingBook3.0`，
工作树位于 `.worktree/LingBook3.0`。

> **测试授权约定**：工作树开发期间默认只做编译验证（`./gradlew :app:compileDebugKotlin`），
> 不做实机/模拟器测试。执行本文档中的实机测试前，先确认用户已明确授权本次测试。

## 0. 新特性总览

| 特性 | 核心文件 | 数据表 |
|---|---|---|
| 分层提示词（人格/记忆/底线/环境/工作流清单） | `domain/agent/SystemPromptBuilder.kt` | — |
| 长期记忆（remember/search_memory/forget_memory） | `domain/tool/memory/MemoryTools.kt` | `agent_memories` |
| 定时通知 notice（user/self 双轨） | `data/reminder/NoticeScheduler.kt`、`NoticeExecutionService.kt`、`domain/tool/notice/NoticeTools.kt` | `agent_notices` |
| 手机操控 Tier1 Intent | `domain/tool/phone/PhoneTools.kt` | — |
| 手机操控 Tier2 无障碍 | `data/phone/LingjiAccessibilityService.kt`、`domain/tool/phone/ScreenTools.kt` | — |
| 手机操控 Tier3 截屏视觉 | `data/phone/ScreenCaptureService.kt`、`domain/tool/phone/ScreenshotTool.kt`、`data/remote/ToolImageInjection.kt` | — |
| 工作流（Markdown 节点图） | `domain/workflow/WorkflowRunner.kt`、`NodeControlTools.kt`、`WorkflowMarkdown.kt`、`domain/tool/workflow/WorkflowTools.kt`、`ui/screens/WorkflowScreens.kt` | `agent_workflows`、`workflow_nodes`、`workflow_runs`、`workflow_run_messages` |
| 记忆管理页 | `ui/screens/MemoryScreen.kt`、`ui/viewmodel/MemoryViewModel.kt` | `agent_memories` |
| MCP 接入（Streamable HTTP） | `data/mcp/McpClient.kt`、`McpManager.kt`、`ui/screens/McpScreen.kt` | `mcp_servers` |

数据库当前版本 **32**（迁移链 23→24 记忆/通知，24→25 工作流，25→26 节点 Markdown，26→27 MCP 配置，27→28 起逐步扩展助理与会话能力，31→32 消息树）。

## 1. 环境准备

### 构建与安装

```bash
cd .worktree/LingBook3.0
./gradlew :app:compileDebugKotlin        # 编译验证
./gradlew :app:installDebug              # 多设备时前置 ANDROID_SERIAL=<serial>
```

### adb 注意事项（Git Bash 环境）

- 命令前置 `adb start-server; adb wait-for-device`（守护进程可能被回收）。
- 远程路径会被 Git Bash 误转：pull/push 一律加 `MSYS_NO_PATHCONV=1`。
- 受保护广播（TIME_SET / BOOT_COMPLETED）需先 `adb root`（仅模拟器可行）。
- 导出 Room 数据库**必须连 `-wal` 一起导出**，否则读到旧快照：

```bash
adb shell am force-stop com.lingji.app
adb shell "run-as com.lingji.app cat databases/lingji_database > /data/local/tmp/lj_db"
adb shell "run-as com.lingji.app cat databases/lingji_database-wal > /data/local/tmp/lj_db-wal"
MSYS_NO_PATHCONV=1 adb pull /data/local/tmp/lj_db ./lj_db
MSYS_NO_PATHCONV=1 adb pull /data/local/tmp/lj_db-wal ./lj_db-wal
# python sqlite3 打开主库即自动合并 WAL
```

- 回写时：python 连接 commit+close 会把 WAL 合并进主库并删除本地 -wal；
  此时只推主库，并在设备侧 `rm -f databases/lingji_database-wal databases/lingji_database-shm`（app 必须已 force-stop）。
- 控制台打印中文/emoji 用 `sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8')` 避免 GBK 编码错误。

### 注入模型配置（LLM 相关测试的前提）

```sql
INSERT INTO model_configs (id, alias, provider, baseUrl, apiKey, modelName, thinkingLevel, createdAt, updatedAt)
VALUES ('test-model', '测试模型', 'OPENAI', '<baseUrl>', '<apiKey>', '<modelName>', 'OFF', <now_ms>, <now_ms>);
UPDATE settings SET primaryModelId = 'test-model' WHERE id = 'singleton';
```

provider 取值见 `domain/model/Models.kt` 的 APIProvider 枚举。视觉测试需选支持视觉的模型
（`ProviderRegistry.supportsVision` 判定）。

### 迁移验证

```sql
PRAGMA user_version;  -- 期望 32
SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'agent_%' OR name LIKE 'workflow_%';
```

## 2. 记忆功能

前提：已注入模型配置。

1. 首页助理对话发送「记住我叫阿哲，生日是 12 月 3 日」。
2. 期望：agent 调用 `remember`（生日/称呼应为 category=profile）；回读 `agent_memories` 有对应行。
3. 新对话问「我叫什么？」→ 期望调用 `search_memory` 或直接用注入的 `<user_profile>` 回答。
4. 「忘掉我的生日」→ 期望 `forget_memory` 实际删除该行。
5. 边界：profile 上限 20 条，超出时 remember 返回 INVALID_PARAMETER 并建议合并；
   重复 content 返回「已经记过」而非新行。
6. 单笔记内对话同样可用记忆工具（SINGLE_NOTE_TOOLS 已包含）。
7. **管理页**：设置 → 记忆管理 → 按类别分组（档案/偏好/事件/事实）；
   手动新增（选类别+内容）、编辑、删除均即时落库；档案满 20 条时新增被拦截并提示。

## 3. 定时通知 notice

### user 轨（无需 LLM）

1. 注入一条未来 30 秒触发的通知：

```sql
INSERT INTO agent_notices VALUES ('<uuid>', 'user', '测试通知', <now_ms+30000>, 'pending', NULL, <now_ms>, <now_ms>);
```

2. 触发重排（需 adb root）：

```bash
adb shell am broadcast -a android.intent.action.TIME_SET -n com.lingji.app/.data.reminder.ReminderRestoreReceiver
```

3. 到点后 `adb shell dumpsys notification --noredact | grep 灵记` 期望「灵记助理提醒」；
   该行 status 变 done。过期的 user 通知在重排时立即补发。

### self 轨

- **保底轨（无需 LLM）**：注入 `triggerAt` 在过去、status=pending 的 self 通知 →
  `adb shell am start -n com.lingji.app/.MainActivity` →
  期望 NoticeExecutionService 启动；AI 未配置时优雅失败：
  通知「定时任务未能执行」、status=failed、`home_conversations` 出现 id=`agent-notice-inbox`（助理动态）及失败留言。
- **完整轨（需 LLM）**：注入未来触发的 self 通知（内容如「把测试笔记标题改成已签到」）→
  到点期望 FGS 执行 agent loop → status=done、result 有汇报文本、助理动态会话有记录、完成通知 posted。
- 后台启动被拒时 status 回退 pending，下次打开应用补执行（日志 tag `AgentNotice`）。
- 工具路径：对话「两分钟后提醒我喝水」→ `notice` 工具建 user 通知；
  「五分钟后你帮我把 XX 笔记加一条碎片」→ self 通知，结果 note 字段含「尽力按时」诚实声明。

## 4. 手机操控

### 无障碍开启（测试可用 adb 直接开，无需 UI）

```bash
adb shell settings put secure enabled_accessibility_services com.lingji.app/.data.phone.LingjiAccessibilityService
adb shell settings put secure accessibility_enabled 1
# 关闭：
adb shell settings put secure enabled_accessibility_services ""
adb shell settings put secure accessibility_enabled 0
```

### Tier1 Intent

对话「打开计算器」→ `open_app` 启动成功；「给 10086 打电话」→ `dial` 打开拨号盘（不自动拨出）。
重名应用返回 AMBIGUOUS_MATCH 候选。`open_settings(page=accessibility)` 可跳无障碍设置页。

### Tier2 屏幕操控

1. 先打开任意应用，对话「看看我屏幕上有什么」→ `get_screen` 返回编号元素列表。
2. 「点第 N 个」→ `click(index)`；「输入 XXX」→ 先 click 输入框再 `type_text`。
3. 未开无障碍时所有屏幕工具返回 ACCESSIBILITY_DISABLED 并引导 open_settings。
4. 锁屏/FLAG_SECURE 界面 get_screen 报「没有可读取的窗口」。

### Tier3 截屏视觉

1. 需视觉模型 + 用户授权：对话「截屏看看」→ 首次弹「允许灵记查看屏幕」说明框 →
   系统 MediaProjection 授权 → 通知栏出现「灵记屏幕捕获已开启」（可停止）。
2. 成功后截图作为多模态消息注入，模型下一轮按坐标 tap。
3. 无视觉模型时 screenshot 返回 INVALID_PARAMETER；未授权返回 SCREEN_CAPTURE_DISABLED 并置位弹窗。
4. 验证注入：logcat 无崩溃，模型回复应描述屏幕内容。
5. **聊天发图渲染**：首页对话发送图片，气泡直接渲染图片（Markdown data URI，MarkdownView 支持），
   随消息落库，切换会话再回读仍可见（不再是「[附N张图片]」占位）。

## 5. 工作流

### 节点 Markdown 协议

每个节点是一篇 Markdown，四个强制字段（一级标题，保存时校验存在且非空）：

```markdown
#描述
打开计算器应用（所有节点的描述会组装成任务总览，注入每个节点上下文）
#代理者
手机操作
#操作与结束条件
调用 open_app 打开计算器。预期：计算器在前台。不符：wait 2000 后重试一次，仍失败则 abort。
#下个节点名称
询问用户
```

- `#代理者`：决定工具集，注册表在 `WorkflowAgents.kt`，当前仅「手机操作」，新增代理类型注册一行。
- `#下个节点名称`：跳转目标，多个用英文分号 `;` 隔开（分支）；特殊值「结束」表示完成工作流；
  目标必须是已有节点名（保存时校验）。允许指回先前节点（循环），引擎用访问次数上限
  （max(30, 节点数×5)）防死循环。
- 图示以 `![图示](data:image/jpeg;base64,...)` 内嵌，运行时提取为多模态消息；
  注入上下文的全文用〔图示〕占位。
- 入口节点 = 列表第一个节点。新建节点预填四字段模板（描述/操作留空待填）。

### 创建

- UI：设置 → 工作流 → 右上 + → 填名称/描述 → 添加节点（必填节点名称 + Markdown，可插入模板/图示）→ 保存。
  保存校验失败会 toast 第一条错误（缺字段、代理者未知、跳转目标不存在、重名等）。
- 对话：完成一次多步手机任务后「把这次操作存成工作流」→ `save_workflow`（nodes 为 {name, markdown, image_numbers?}）。
- DB 注入（无 LLM 测引擎）：

```sql
INSERT INTO agent_workflows VALUES ('wf-test', '测试流程', '测试用', <now>, <now>);
INSERT INTO workflow_nodes VALUES ('n1', 'wf-test', 0, '打开计算器',
 '#描述
打开计算器
#代理者
手机操作
#操作与结束条件
调用 open_app 打开计算器。预期：计算器在前台。不符：wait 2000 重试一次。
#下个节点名称
询问用户', <now>, <now>);
INSERT INTO workflow_nodes VALUES ('n2', 'wf-test', 1, '询问用户',
 '#描述
问用户是否继续
#代理者
手机操作
#操作与结束条件
调用 ask_user 问「要继续吗？」，得到回答后 go_next 到「结束」。
#下个节点名称
结束', <now>, <now>);
```

### 执行与验证

1. 列表页「运行」或对话 `run_workflow` → 跳转执行页（路由 `workflow_run/{runId}`）。
   启动前引擎会再跑一次校验，不通过直接报错。
2. 期望：执行页按节点名显示进度；`workflow_run_messages` 累积 system/agent 留言；
   `go_next(node, handoff)` 显式指名跳转，handoff 注入目标节点上下文。
3. **跳转合法性**：go_next 的 node 不在当前节点「下个节点名称」内时返回 INVALID_PARAMETER + allowed 列表。
4. **分支/循环**：构造 A→B;C 两目标节点，观察模型按屏幕状态选择；构造 A→B→A 循环，
   验证访问上限触发 failed「疑似死循环」。
5. ask_user 节点：run status=paused，执行页出现问题卡片（可附截图）；
   输入回答发送 → `WorkflowRunner.resume` 继续；回答作为 user 留言落库。
6. 「终止执行」→ status=aborted；running 中终止走协程取消（NonCancellable 清理）。
7. 完成/终止/失败均发系统通知（渠道 agent_notices）。
8. **中断恢复**：running 中 force-stop app → 重新打开工作流列表 →
   `recoverStaleRuns` 把遗留 running 标记 failed 并留言「应用曾被系统终止」。
9. 节点超过 16 步未跳转 → failed；AI 未配置 → 立即 failed。
10. 删除保护：有 active run 的工作流不可删（工具与 UI 均拦截）。
11. **迁移验证**：用 v25 旧库（结构化节点）升级到 26，旧节点应被合成 Markdown
    （标题→描述，指示+判据→操作与结束条件，线性后继→下个节点名称，末节点→结束）。

### 引擎行为要点（审查代码时对照）

- 节点上下文 = 任务总览（所有节点描述）+ 完整工作流 Markdown（图示占位）+ 当前节点名/代理者 + 上一节点 handoff；
  当前节点图示作为首条多模态 user 消息注入。
- 节点工具集 = 代理者对应工具（WorkflowAgents 注册表）+ go_next/abort/ask_user/wait。
- 运行状态机：running→(paused⇄running)→done/aborted/failed；currentNodeName 落库。
- 截图经 ToolImageInjection 注入节点上下文（每运行独立图片编号）。

## 6. MCP 服务器

传输为 Streamable HTTP（stdio 需本地进程，Android 不适用）。客户端见 `data/mcp/McpClient.kt`：
JSON-RPC 2.0 POST，Accept 双声明，响应兼容普通 JSON 与 SSE 流，`Mcp-Session-Id` 头自动捕获回传。

### 配置与连接

1. 设置 → MCP 服务器 → 添加：名称（工具前缀）、URL（https://…/mcp）、可选 Token（Bearer）。
2. 保存即尝试连接：initialize（protocolVersion 2025-03-26）→ notifications/initialized → tools/list（翻页上限 5 页）。
3. 状态显示：已连接·N 个工具 / 连接失败·原因 / 未连接 / 已禁用；启用开关切换即连接/断开。
4. 应用启动时 MainActivity 自动连接所有启用服务器（`McpManager.refreshEnabled`）。
5. 无真实服务器时可用 python 起一个最小 Streamable HTTP mock（响应 initialize/tools/list/tools/call 三个方法）验证握手与工具并入。

### 工具并入与调用

1. 已连接服务器的工具以 `mcp__<服务器名>__<工具名>` 命名动态并入 `ToolRegistry.toOpenAITools()`，
   description 带 `[MCP:服务器名]` 前缀；首页助理与子代理可见，单笔记作用域不含。
2. 对话触发 MCP 工具 → `executeTool` 按前缀路由 `McpManager.execute` → tools/call。
3. 结果扁平化为文本（text 拼接；structuredContent 附 JSON）；image 内容转 data URI 存入对话图片存储，
   结果 JSON 带 image_numbers，由 `ToolImageInjection` 注入多模态消息供视觉模型查看（与 screenshot 同一机制）；
   服务器 isError 或 JSON-RPC error → "Error:" 前缀，agent 如实告知。
4. 断开/禁用后调用 → MCP_NOT_CONNECTED 结构化错误，引导用户去设置重连。
5. 编辑服务器 URL/Token 后旧连接断开并重连；删除即断开并移除工具。

## 7. 已知边界（非缺陷）

- 国产 ROM 可能杀无障碍/闹钟/FGS：需自启动 + 电池无限制白名单（首次 self 通知有引导弹窗）。
- FLAG_SECURE 界面（银行类）读不到也截不了。
- 小模型看截图点坐标错误率高：控件树优先，截图补盲。
- notice 第一版不支持重复；工作流节点 pause 后恢复会重建节点上下文（携带用户回答），不保留暂停前的节点内历史。
- 截屏授权一次对应一个捕获会话；从通知栏停止后需重新授权。
- MCP 仅支持 Streamable HTTP 传输；不支持 stdio/WebSocket；HTTPS 证书需有效。
- 聊天发图与 MCP 图片以 base64 随消息存库（与笔记图片同一实践），大量高清图会增大数据库与云同步体积。

## 8. 测试后清理

```sql
DELETE FROM agent_memories; DELETE FROM agent_notices;
DELETE FROM workflow_run_messages; DELETE FROM workflow_runs;
DELETE FROM workflow_nodes; DELETE FROM agent_workflows;
DELETE FROM home_conversations WHERE id = 'agent-notice-inbox';
DELETE FROM model_configs WHERE id = 'test-model';
DELETE FROM mcp_servers;
UPDATE settings SET primaryModelId = '' WHERE id = 'singleton';
```

同时关闭无障碍（见 §4）、从通知栏停止屏幕捕获、删除设备与本地临时 db 文件。