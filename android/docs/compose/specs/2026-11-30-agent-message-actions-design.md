# 设计：agent 对话消息操作与消息树

日期：2026-11-30
状态：已实现（DB v32，编译验证通过；工作树不做实机测试）

> 用户气泡：修改 / 删除；agent 气泡：文字选择 / 复制 / 重试。
> 消息按树管理（分支 + 版本导航），上下文只取活动路径。
> 工作树改动不做实机测试，以编译验证为准。

## [S1] 现状

- `home_messages` 平铺存储：`HomeMessageEntity(id, conversation_id, role, content, tool_calls_json, timestamp, updatedAt)`，按 timestamp 排序即对话。
- 已接入云同步：`SyncRepository` 按 `updatedAt` 水位线增量同步，删除走墓碑。
- agent 一个回合可能产生多行（assistant + tool 行），UI 层 `HomeChatMessage` 同样平铺。
- 气泡渲染为 Markwon TextView（`AndroidView`），碎片气泡已有长按复制先例。

## [S2] 消息树模型

采用 ChatGPT 式分支树，**节点 = 消息行，回合 = 子树**：

- `HomeMessageEntity` 新增 `parent_id: String?`：
  - 用户消息的 parent = 上一 agent 回合的**末条 assistant 消息**（首条为 null）；
  - agent 回合内部（assistant/tool 行）按产生顺序线性链 parent。
- `HomeConversationEntity` 新增 `active_leaf_id: String?`：当前活动路径末端。
- **活动路径** = 从 leaf 沿 parent 回溯到根再反转；LLM 上下文组装只取活动路径上的消息。
- **兄弟版本** = 同 parent_id 的消息，按 timestamp 排序。修改用户消息、重试 agent 回合都产生兄弟分支，旧分支完整保留。

### 回合粒度

重试/版本切换以**整个 agent 回合**为单位（assistant + 其 tool 行一起切换），版本导航器挂在回合末条 assistant 气泡上。用户消息的版本导航挂在该用户气泡上。

## [S3] 操作语义

| 操作 | 气泡 | 行为 |
|---|---|---|
| 修改 | 用户 | 原文填入输入区（或行内编辑），发送后创建同 parent 的兄弟用户消息，切换活动路径并从该点重新生成 agent 回合；旧分支保留 |
| 删除 | 用户 | 二次确认（复用 `DeleteConfirmDialog`）后删除该节点**及全部后代**；若活动路径经过被删子树，活动 leaf 回退到最近幸存兄弟子树的 leaf，无兄弟则回退到 parent |
| 文字选择 | agent | Markwon TextView `setTextIsSelectable(true)`，原生选择手柄 + 系统 COPY 浮层 |
| 复制 | agent | 操作行按钮，复制整条消息原文（markdown）到剪贴板 |
| 重试 | agent | 以该回合的 parent（用户消息）为根新建兄弟回合，重新生成；旧回合保留为旧版本 |

- 操作行入口：点击气泡弹出（复制/重试 或 编辑/删除），不打扰正常阅读。
- 流式生成中禁用编辑/删除/重试。
- 版本导航器：有兄弟版本的气泡显示 `‹ 2/3 ›`，点击切换活动路径（整回合子树 swap），切换后列表滚动定位到该气泡。
- **主动气泡（「助理动态」）例外**：无用户上文，不提供重试与编辑；提供复制与删除（用户主权）。

## [S4] 工具副作用诚实原则

重试/修改后重新生成**不回滚已执行的工具副作用**（已创建的笔记、已发的 notice 不会撤销），且重生成可能重复执行操作。对策：

- 提示词注明"重试上下文中已执行过的工具操作，避免重复创建"；
- 含 tool 行的回合重试时，操作行给一行轻提示"重新生成不会撤销已执行的操作"；
- 不做自动回滚（工具副作用不可逆是常态，假回滚更危险）。

## [S5] 数据迁移与同步

- DB 迁移（与灵记想说统一规划版本号，当前基线 v27）：
  - `home_messages` 加 `parent_id`；存量数据按 conversation 内 timestamp 顺序回填为线性链；
  - `home_conversations` 加 `active_leaf_id`，回填为各会话最后一条消息。
- 云同步：`parent_id` 随消息载荷同步；`active_leaf_id` 为会话级字段按 LWW 合并；子树删除 = 子树内每行各立墓碑。两端分别编辑不同分支时行级 LWW 不冲突，活动路径以最后写入端为准。
- 按 AGENTS.md 云同步验证规范做端到端用例（工作树内不实机测试，编译 + 逻辑验证为准）。

## [S6] 范围

第一期仅 agent 对话（现 HomeChatSheet AGENT 模式，三页重构后为 Lingent 页）。笔记页 ASK 聊天暂不接入消息树。