# 历史归档

[当前文档](../README.md) · [当前待办与验收](../../NEXT.md) · [现行发布流程](../release/README.md)

这里保留旧版调研、设计、开发计划和验收结果，方便追溯行为和取舍。文中的绝对路径、旧模块名、协议版本、测试条件和发布命令反映当时环境。查现行实现请从[架构导航](../architecture/README.md)开始。

## Android 功能沿革

| 主题 | 设计或调研 | 实施与验证 |
| --- | --- | --- |
| 公式与 PDF | — | [离线 MathJax](android/compose/plans/2026-06-25-local-mathjax-pdf.md) · [纸张背景](android/compose/plans/2026-06-25-pdf-paper-background.md) |
| Agent 工具 | [工具层设计](android/compose/specs/2026-06-30-agent-tool-layer-design.md) | [实施计划](android/compose/plans/2026-06-30-agent-tool-layer.md) · [编辑替换](android/compose/plans/2026-07-09-edit-replace-tool.md) · [错误码与验收](android/compose/specs/2026-11-21-agent-tool-layer-fix.md) |
| 首页会话 | [对话设计](android/compose/specs/2026-07-02-home-ai-chat-design.md) | [初版计划](android/compose/plans/2026-07-02-home-ai-chat.md) · [上传图片](android/compose/plans/2026-07-09-home-agent-image-upload.md) |
| 文件夹 | [设计](android/compose/specs/2026-07-06-folder-feature-design.md) | [实施计划](android/compose/plans/2026-07-06-folder-feature.md) · [拖动排序](android/compose/plans/2026-07-06-folder-drag-reorder.md) |
| 修改与撤销 | [撤销设计](android/compose/specs/2026-07-20-agent-note-undo-design.md) | [实施计划](android/compose/plans/2026-07-20-agent-note-undo.md) · [验收报告](android/compose/reports/agent-note-undo.md) |
| 删除与导入 | [删除确认](android/compose/specs/2026-08-16-delete-confirmation-design.md) | [删除计划](android/compose/plans/2026-08-16-delete-confirmation.md) · [验收报告](android/compose/reports/delete-confirmation.md) · [导入后不可见](android/compose/reports/import-note-invisible-fix.md) |
| 模型配置 | [默认思考档位](android/compose/specs/2026-11-21-thinking-default-high.md) · [模型目录与版本](android/compose/specs/2026-11-21-ime-sync-version-model-catalog.md) | [轻量模型](android/compose/plans/2026-07-09-lite-model.md) |
| 输入与大屏 | [横屏与折叠屏调研](android/landscape-image-mouse-foldable-research.md) · [图片与鼠标交互](android/compose/specs/2026-11-29-notebook-image-mouse-foldable-design.md) | [回车键行为](android/compose/plans/2026-07-09-enter-key-orientation-behavior.md) |
| Lingent | [消息树](android/compose/specs/2026-11-30-agent-message-actions-design.md) · [内联 HTML](android/compose/specs/2026-11-30-inline-html-visual-design.md) · [灵记想说与习惯系统](android/compose/specs/2026-11-30-lingent-xiangshuo-design.md) | [3.0 测试指南](android/3.0-test-guide.md) · [审查记录](android/3.0-review.md) |

## 桌面端与早期发布

- [桌面端技术选型与开发方案](desktop/Desktop-Client-Plan.md) · [核心模块抽离记录](desktop/CORE-MIGRATION.md)
- [Android 1.2.0 发布计划](android/1.2.0-release-plan.md) · [早期更新说明](android/early-release-notes.md)
- [Android 3.1.0 验收报告](../../android/docs/evidence/3.1.0/TEST_REPORT.md)与[截图证据](../../android/docs/evidence/)保留在原路径。当前更新日志源仍在 [android/docs/changelog](../../android/docs/changelog/current.md)。
- 源码注释中的[工具层旧入口](../../android/docs/compose/specs/2026-11-21-agent-tool-layer-fix.md)仍可跳转到错误码和验收记录。
