# 接入 Android 模型供应商

[开发指南](README.md) · [Android 约定](../../android/AGENTS.md) · [服务端模型目录](../../server/README.md#维护模型目录)

先确认需要修改的是模型列表、请求格式，还是设置界面。增加同一供应商的可选模型时，优先检查内置列表与云端目录覆盖关系。已有供应商的认证、默认值或界面变化只修改对应实现。

## 新增供应商

源码路径相对 [com.lingji.app](../../android/app/src/main/java/com/lingji/app/)。参考一个请求格式相近的现有实现，避免把供应商差异放进公共调用路径。

1. **定义标识。** 在 [Models.kt](../../android/app/src/main/java/com/lingji/app/domain/model/Models.kt) 的 `APIProvider` 中追加枚举值。持久化配置的 `id` 必须与枚举名一致，保留旧值不变。模型预设放在供应商自己的文件里。
2. **登记配置。** 在 [domain/provider](../../android/app/src/main/java/com/lingji/app/domain/provider/) 下实现 `ProviderConfig`，提供显示名资源、默认地址、模型列表、默认模型、`defaultThinkingLevels`、认证头与前缀。在 `ProviderRegistry` 的 `configs` 中注册。逐模型检查 `supportsVision` 和 `thinkingLevels`。后者为 `null` 时继承供应商默认值，空列表表示不支持思考。
3. **定义请求。** 在 [data/remote/strategy](../../android/app/src/main/java/com/lingji/app/data/remote/strategy/) 实现或复用 `RequestStrategy`，在 `RequestStrategyRegistry.get` 增加分支。核对鉴权头、模型名、端点、流式字段、思考开关和工具回执。即使兼容 Chat Completions，也要核对专属字段。不要在 `LLMService.kt` 按供应商拼装请求。
4. **接入设置。** 在 [ui/settings](../../android/app/src/main/java/com/lingji/app/ui/settings/) 内增加对应的 `...SettingsUI.kt`，通过 `ProviderEndpointSettings.kt` 分发端点设置。无预设时可留空分支。`ModelConfigEditorDialog.kt` 从注册表读取模型并处理切换。检查 `ProviderDisplayName.kt` 和已有枚举分支。不要向 `SettingsScreen.kt` 添加专属分支。
5. **补齐资源。** 按供应商分组维护 [strings.xml](../../android/app/src/main/res/values/strings.xml)。确认新增、编辑、保存和重启后仍能选择该模型。

## 验收

- 核对默认地址、手填地址、云端目录覆盖及内置回退。切换模型后思考档位必须有效。需回传推理历史的供应商同时检查 `requiresReasoningHistory`。
- 使用虚构凭据验证请求体和头部，覆盖开关两种状态、连续工具调用及错误提示。参考 [请求策略测试](../../android/app/src/test/java/com/lingji/app/data/remote/strategy/) 和 [注册表测试](../../android/app/src/test/java/com/lingji/app/domain/provider/)。
- 在 `android/` 执行 `.\gradlew.bat :app:compileDebugKotlin :app:testDebugUnitTest`。按 [Android 安装约定](../../android/AGENTS.md#验证与安装)同步到可用模拟器。
- 用户界面的「测试连接」会发送 `PING`，关闭思考，按不区分大小写的完整单词 `ok` 或 `pong` 判断成功。一次连接成功不能覆盖视觉输入、工具调用和多轮响应，按供应商声明的能力分别验证。
