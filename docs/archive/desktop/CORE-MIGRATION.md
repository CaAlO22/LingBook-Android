# Desktop-Ling · P0.5 core 抽离记录

> 日期：2026-12-02  
> 工程：`I:\LingBook\Desktop-Ling`（独立 Gradle 工程，不影响 `Andriod-Ling`）  
> 环境：JDK 21.0.8 · Kotlin 2.3.21 · Gradle 8.14.3 · CMP 1.13.0

## 1. 结果

- `:core` 编译通过，`gradle test` 16 个用例全部通过（协议编解码 4、同步 9、LLM 请求 3）。
- `:desktopApp`、`:syncServer` 占位模块编译通过；`:core:verifyCorePurity` 静态闸门通过（无 `android.*` / `dagger.*` / `androidx.compose.*`）。
- Android 源码零改动（本轮只读取复制）。

## 2. core 纳入了什么（37 文件 / 3,785 行）

| core 包 | 来源（Android） | 行数 | 处理 |
|---|---|---:|---|
| `com.lingji.core.model` | `domain/model/*` | 386 | 原样复制 |
| `com.lingji.core.provider` | `domain/provider/*`（含 8 家配置） | 709 | `displayNameRes: Int` → `displayNameKey: String`；`RemoteModelCatalog` 去 Compose，改 `@Volatile` 快照 |
| `com.lingji.core.llm`（含 `models` / `strategy`） | `data/remote/LLMService.kt`、`models/*`、`strategy/*` | 1,081 | 原样 + 去除 `@Inject/@Singleton` |
| `com.lingji.core.sync` | `data/sync/SyncProtocol`、`DeviceIdFormat`、`data/remote/sync/SyncApi`、`ModelCatalogDto` | 1,220（含新增接口与 SyncRepository 移植） | `SyncRepository` 接口化重写；`SyncApi` 实现 `SyncTransport` |
| `com.lingji.core.codec` | `util/Codec82.kt` | 123 | 原样 |
| `com.lingji.core.mcp` | `data/mcp/McpClient.kt` | 266 | 原样（McpManager 未纳入，见下） |

### SyncRepository 解耦

Android 原版 955 行，依赖 11 个 Room DAO、`android.util.Log`、`UpdateChecker`、`TodoReminderScheduler`。core 版保留全部同步算法（版本闸门、增量推送、拉取应用、LWW、回声水位线、墓碑 30 天清理、覆盖云端、合并/覆盖恢复），并把平台细节收敛为接口：

| 接口 | 替代 | 桌面桩实现 |
|---|---|---|
| `SyncLocalStore` | 11 个 DAO + 实体反序列化 | `InMemorySyncLocalStore`（内存） |
| `SyncLogger` | `android.util.Log` | `NoopSyncLogger` |
| `PostSyncHook` | `TodoReminderScheduler.refreshAll()` | 空实现，桌面可刷新 UI |
| `SyncTokenStore` | `UpdateChecker.getTokenSnapshot/applyRemoteTokens` | `EmptySyncTokenStore` |
| `SyncConfigStore` | `SyncConfigStore`（SharedPreferences + ANDROID_ID） | `InMemorySyncConfigStore` |
| `SyncTransport` | 直接依赖 `SyncApi` | `SyncApi` 即生产实现；测试用 Fake |

## 3. 未纳入项与原因

| 模块 | 原因 |
|---|---|
| `data/mcp/McpManager.kt` | 依赖 `McpServerDao/Entity` 与 `domain/tool` 的 JSON/错误抽象，需先抽工具层；`McpClient` 已纳入 |
| `domain/tool/*` | 除 `ToolRegistry` 的 `Context/Lazy` 外，各工具实现依赖 Repository/Compose；按方案"逐步纳入"，P0.5 不做 |
| `domain/workflow/*` | `WorkflowRunner` 依赖 `Context`；手机节点不可复用 |
| `domain/dream/*` | `DndPolicy` 依赖 `NotificationManager`；策略层可后续抽 |
| `data/sync/SyncManager`、`ModelCatalogRepository`、`LanServerScanner` | 依赖 Android 生命周期/Context/协程调度；桌面可基于 core 重写薄壳 |
| `data/remote/UpdateChecker` | 与 Android 安装器/SharedPreferences 绑定，桌面更新器另做 |
| `data/db/*`、`ui/*` | Room/Compose Android，按方案不复用 |

## 4. 包名 / 命名映射

| Android | core |
|---|---|
| `com.lingji.app.domain.model` | `com.lingji.core.model` |
| `com.lingji.app.domain.provider` | `com.lingji.core.provider` |
| `com.lingji.app.data.remote`（LLMService） | `com.lingji.core.llm` |
| `com.lingji.app.data.remote.models` | `com.lingji.core.llm.models` |
| `com.lingji.app.data.remote.strategy` | `com.lingji.core.llm.strategy` |
| `com.lingji.app.data.sync` / `data.remote.sync` | `com.lingji.core.sync` |
| `com.lingji.app.util.Codec82` | `com.lingji.core.codec.Codec82` |
| `com.lingji.app.data.mcp.McpClient` | `com.lingji.core.mcp.McpClient` |
| `ProviderConfig.displayNameRes` | `displayNameKey`（值为原 string 资源名） |
| `SyncRepository` 构造参数（11 DAO 等） | `SyncLocalStore / SyncLogger / PostSyncHook / SyncTokenStore / SyncTransport` |

## 5. 测试覆盖

- `Codec82Test`：LING82 / LING64 往返、中文与 emoji、纯 JSON 兼容、非法输入。
- `SyncProtocolTest`：版本归一化（缺失/0/负数 → 1）、版本闸门。
- `SyncRepositoryTest`：服务端过旧拒推且水位线不动；成功后水位线取推送+拉取最大值；第二轮空变更；失败不推进；墓碑推送与远端墓碑删除；合并恢复只覆盖更旧记录；覆盖云端重置水位线后全量回推。
- `LLMRequestTest`：`/v1` → `/v1/chat/completions`、`/responses` 原样、Bearer 与 `api-key` 鉴权头、请求体 model/messages/reasoning_effort。

## 6. 下一步建议

1. P1 用 JDBC 实现 `SyncLocalStore`，`InMemorySyncLocalStore` 保持为测试替身。
2. 桌面 `SyncConfigStore` 落 JSON/首选项并实现 `ensureDeviceId`（套用 `DeviceIdFormat`）。
3. 抽 `domain/tool` 的工具抽象（去掉 `Context`）后再纳入 `McpManager` 与工具层。
4. 加 CI：`gradle :core:check` 已含纯净度闸门，可直接作为流水线任务。
5. Android 接入 core 单独立项（Kotlin 1.9 → 2.x），本轮不动 Android。
