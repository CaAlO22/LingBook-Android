# 灵记 · 仓库开发约定

在对应模块中工作。根目录没有 Gradle 工程。Android 改动同时遵守 [android/AGENTS.md](android/AGENTS.md)。面向用户的功能说明放在各端 README，开发入口见[文档索引](docs/README.md)。[历史归档](docs/archive/README.md)记录当时的设计和测试结果，其中的命令、路径与待办不代表当前要求。

## 从任务找到代码

| 改动 | 先读 | 验证 |
| --- | --- | --- |
| Android 页面、存储、分享 | [Android 代码导航](docs/architecture/README.md#android) · [验收场景](NEXT.md) | Android 编译、单测和可用模拟器 |
| Android 模型供应商 | [适配步骤](docs/development/providers.md) | 注册、端点、请求体、目录覆盖及连接测试 |
| 桌面笔记、打包和 Windows 工具 | [桌面代码导航](docs/architecture/README.md#桌面端) · [桌面验证](docs/development/README.md#桌面端) | 在 `desktop/` 运行完整 `build`，用独立目录做界面与重启测试 |
| 共享工具、会话、提示词或工作流 | [共享 Agent](shared/agent/README.md) | Android 构建与单测、桌面完整构建和 `verifyCorePurity` |
| 同步与主动任务 | [协议与交接](docs/architecture/agent-coordination.md) · [同步验证](docs/development/sync.md) | 同时核对两端客户端、Python 和 Ktor，跑协议测试和模拟器联调 |
| 版本、签名或发布 | [发布流程](docs/release/README.md) | 按对应平台核对日志、构建、标签、附件和更新地址 |

[构建和测试命令](docs/development/README.md) · [故障排查](docs/troubleshooting/README.md)

## 跨模块约定

- 源码注释、界面文案与文档以中文为主。改动构建、权限、模块边界、配置或流程时，同步更新本文对应入口和负责说明的文档。
- 工具、提示词、消息分支和工作流优先复用 `shared/agent`，保持 Kotlin 1.9 兼容。平台能力通过适配层接入。`shared/core` 含桌面专用代码，不供 Android 引用。生产代码不得引用仓库外实验实现。
- 工作提示弹窗完整展示模型服务返回的 reasoning、thinking 或 analysis 内容。整理或重构笔记时，为新碎片产生或修改的知识点附上 `【#编号】` 或 `【#编号1,#编号2】`。
- 单篇导出写入 `LING64GZ:`，读取保留 `LING82GZ:` 和纯 JSON 兼容性。回归检查正文、图片、索引及子项引用。旧 Web 工程只保留在历史中。
- Room 迁移与同步协议分别维护。修改主动任务时，检查闹钟、开机恢复、前台补算是否统一经过 `DreamExecutionGate`。同步的安装实例标识与可编辑设备 ID 分开管理。
- 验证使用独立测试库。每轮在仓库外新建证据目录，优先查库与日志，截图只截目标窗口。个人笔记、凭据、数据库、打包产物和临时证据不入库。
