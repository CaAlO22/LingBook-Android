# 设计：对话内联 HTML 图示（快照 + 沙箱交互）

日期：2026-11-30
状态：H1 已实现（chart.js v4.4.1 内置，编译验证通过）；H2 交互 sheet 已一并实现，mermaid 未内置

> 模型在回复中输出 ```html 围栏块，前端在对话流内联渲染为轻量图示区域。
> 架构：**内联静态快照 + 点开全屏沙箱交互**；安全：**断网沙箱 + 库白名单本地供给**。
> 工作树改动不做实机测试，以编译验证为准。

## [S1] 协议（用户拍板）

- 约定 ```html 围栏块。消息解析为"markdown 段 + HTML 块"交替序列：markdown 段走现有 Markwon `MarkdownView`，HTML 块走新组件 `HtmlVisualView`。
- HTML 块是**原子**的：流式期间围栏未闭合显示占位卡片（"正在生成图示…"），闭合后渲染一次；不渲染半截 HTML。
- 数据库不动：消息原文本就含围栏块，渲染端解析即可。供应商无关，任何模型可输出。
- 提示词/工具说明书约定：图示用 ```html，内容完全自包含（内联 CSS/JS），或使用白名单库（见 [S3]）；禁止引用白名单外的任何外部资源。

## [S2] 内联快照管线（解决列表性能 / 高度测量 / 滚动冲突）

1. HTML 块闭合后，在后台 WebView 以气泡实际宽度离屏渲染；JS 上报文档高度（ResizeObserver → bridge）撑开 WebView。
2. 渲染就绪（JS `onReady` 信号，chart 类库绘制完成）后截图为 Bitmap；超时守卫（默认 5s），失败降级为"渲染失败，点击重试/查看源码"卡片。
3. 气泡内显示 Bitmap（`Image`）+ "点击查看可交互版本"角标。**内联层是纯图片**：零嵌套滚动冲突、零 LazyColumn 回收成本、任意数量图示不卡。
4. 点击 → 全屏沙箱 WebView sheet 跑活的 HTML（同一时刻至多一个活 WebView），关闭即销毁。
5. **快照失效 key = (html 内容 hash, 宽度档, 主题)**：折叠屏内外屏/分屏导致宽度变化、深色模式切换时重渲染。内存 LRU 缓存，miss 即重渲。
6. HTML 大小上限（默认 64KB），超限降级为源码卡片。

## [S3] 沙箱与库白名单（用户拍板：白名单放行常用库）

**白名单落地为"本地内置供给"，而非远程 CDN 放行**——即使白名单内的 CDN 主机，URL 路径/查询串仍可携带隐私数据外泄（`https://cdn.jsdelivr.net/...?data=<对话内容>`），且 CDN 本身可被投毒。本地供给给模型同样的库可用性，外泄面为零：

- 网络**全断**：`shouldInterceptRequest` 拦截一切 http/https 请求。
- 白名单库随 APK 内置于 assets，经 `WebViewAssetLoader` 以 `https://appassets.androidplatform.net/assets/...` 供给。
- **CDN URL 重写**：拦截器把模型习惯写的已知 CDN 路径（如 `cdn.jsdelivr.net/npm/chart.js@4...`）映射到本地对应文件——模型按习惯写 CDN 引用也能命中白名单；白名单外的一切请求返回空响应。
- 首批白名单：chart.js（图表）、mermaid（流程/时序图，体积大，可二期）。后续按需增补，增补 = 加 asset + 映射表一行。
- 其余加固：`allowFileAccess=false`、`allowContentAccess=false`、禁下载、禁地理定位、`shouldOverrideUrlLoading` 阻断一切跳转、注入 CSP（default-src 'self' appassets: data: blob:; 禁 connect-src 外联）。
- 快照 WebView 与交互 WebView 用同一沙箱配置；交互层 JS 启用，快照层同样需要 JS（chart 绘制）。

## [S4] 集成点

- 新组件：`HtmlVisualView`（快照 Image + 占位/失败态 + 点击）、`HtmlVisualSheet`（全屏交互）、`HtmlSandbox`（WebView 配置/拦截器/桥）、`HtmlSnapshotRenderer`（离屏渲染→截图→LRU）。
- 消息渲染入口（HomeChatSheet agent 消息区，三页重构后 Lingent 页）按 [S1] 分段。
- 主题注入：向 HTML 注入 CSS 变量（背景/前景色随 LingjiTheme），快照 key 含主题。
- 与消息树特性正交：重试/版本切换后按新活动路径重新解析渲染，快照按内容 hash 天然复用。

## [S5] 分期

| 期 | 内容 |
|---|---|
| H1 | 沙箱 + 快照管线 + 围栏解析 + chart.js 白名单（静态图示闭环） |
| H2 | 全屏交互 sheet、mermaid、失败重试/源码查看完善 |

建议排在三页重构（P1）之后：Lingent 独立页是首个宿主，主动气泡后续亦可带图示。