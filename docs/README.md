# 灵记文档

[返回项目首页](../README.md) · [下载 Android 版](https://github.com/CaAlO22/LingBook/releases/latest) · [查看下一步](../NEXT.md)

## 使用灵记

| 我想…… | 阅读 |
| --- | --- |
| 记下第一条碎片，或者把它整理成笔记 | [手机端入门](../android/README.md#第一次记录) · [模型设置](../android/README.md#使用-ai) |
| 在电脑上写长文、使用快捷键或导入 PDF | [Windows 桌面端](../desktop/README.md) |
| 导出与换机 | [手机单篇导出](../android/README.md#导入与导出) · [桌面数据目录](../desktop/README.md#数据与备份) |
| 让手机和电脑使用同一份数据 | [运行服务](../server/README.md) · [选择同步类别](../android/README.md#云同步与备份) · [备份和恢复](../server/README.md#备份与恢复) |
| 了解哪台设备负责主动整理和通知 | [v7 主动任务交接](architecture/agent-coordination.md) |
| 排查启动、连接、同步或更新异常 | [故障排查](troubleshooting/README.md) |

## 开发与维护

| 任务 | 入口 |
| --- | --- |
| 理解模块依赖和数据路径 | [架构与代码导航](architecture/README.md) · [共享 Agent](../shared/agent/README.md) |
| 编译两端、运行测试、验证重启 | [构建与验证](development/README.md) · [同步联调](development/sync.md) |
| 接入供应商或修改可选模型 | [Android 适配](development/providers.md) · [服务端模型目录](../server/README.md#维护模型目录) |
| 打包并发布 | [发布流程](release/README.md) · [本版日志源](../android/docs/changelog/current.md) |
| 查开发约定和待办 | [仓库约定](../AGENTS.md) · [Android 约定](../android/AGENTS.md) · [待办与验收](../NEXT.md) |
| 回顾旧版设计与验收记录 | [历史归档](archive/README.md) |

使用步骤随各端 README 更新。跨端约定维护在架构文档，命令和回归步骤维护在开发指南。已经结束的方案和报告归档时保留日期与原始上下文，仍需跟进的工作在 `NEXT.md` 中列出验收条件。
