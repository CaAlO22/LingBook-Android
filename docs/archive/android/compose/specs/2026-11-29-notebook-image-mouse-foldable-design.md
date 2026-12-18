# 设计：笔记本图片横屏适配、全屏查看器、鼠标交互与折叠屏适配

日期：2026-11-29
状态：待用户确认
关联调研：[横屏图片、鼠标交互与折叠屏适配调研记录](../../landscape-image-mouse-foldable-research.md)

## [S1] 目标与范围

解决四类问题：

1. 笔记本编辑页横屏时图片按宽度撑满，导致横图只能看到上半部分。
2. 缺少全屏图片查看器，无法缩放、拖动、双击复位。
3. 鼠标左右翻页不可用，缺少水平滚轮 / 触控板横滑 / Shift+滚轮支持。
4. 普通手机横屏、平板横屏、折叠屏内外屏需要不同图片策略，且折叠/旋转/分屏时状态应尽量保持。

范围内：

- `NotebookPageEditor` 编辑态图片。
- `MarkdownView` 预览态图片。
- 全屏图片查看器。
- `NotebookEditorArea` 的鼠标横向翻页。
- 折叠/旋转/分屏下的页面、编辑/预览态、滚动位置、查看器状态保持。

范围外：

- 不改图片导入压缩策略（仍为最长边 960px PNG Base64）。
- 不做多图左右滑画廊。
- 不识别铰链 `FoldingFeature`，不写小米机型特判。
- 不引入新依赖。
- 不统一编辑态与预览态的底层渲染路径；只统一尺寸策略、查看器入口和交互。

## [S2] 默认行为定案

| 决策点 | 默认方案 | 说明 |
|---|---|---|
| 普通手机竖屏 | 保持当前 fit-width | 零回归 |
| 普通手机横屏 + 横图/方图 | contain 完整显示，居中留白 | 解决原始痛点 |
| 普通手机横屏 + 竖图 | 保持 fit-width，允许纵向滚动 | 缩到一屏高会看不清；点击进全屏查看细节 |
| 平板 / 折叠内屏等大窗口 | 无论横竖，图片 contain 完整显示 | 大窗口空间足够，完整显示不会过小 |
| 全屏默认态 | contain 完整适配，记为 `scale = 1` | 所有缩放倍率相对适配尺寸 |
| 双击复位 | 动画回到 `scale = 1, offset = 0` | 不做“双击放大到 2x”的第二态 |
| 缩放范围 | `1f..6f`，相对 contain | 到 1f 时 offset 自动归零 |
| 鼠标翻页 | 水平滚轮 / 触控板横滑 + Shift+纵向滚轮 | 左键拖动翻页优先复用 HorizontalPager 现有能力，P0 验证 |
| 查看器入口 | 编辑态 + 预览态都接入 | 共用同一个查看器组件 |
| 窗口断点 | 当前窗口短边 `600dp` | provisional，P0 真机实测后可调常量 |
| 折叠时查看器状态 | 保留相对缩放倍率，offset 按新容器重新钳制 | scale 相对 contain，天然随窗口重算适配基准 |
| `androidx.window` / `configChanges` | 第一阶段都不引入 | 状态保持走 `rememberSaveable` 补齐 |

## [S3] 窗口分类与内联图片尺寸

### S3.1 窗口分类

新文件：`app/src/main/java/com/lingji/app/ui/components/NotebookWindowSize.kt`

```kotlin
enum class NotebookWindowClass { COMPACT, EXPANDED }

fun classifyNotebookWindow(widthDp: Int, heightDp: Int): NotebookWindowClass {
    return if (minOf(widthDp, heightDp) >= 600) EXPANDED else COMPACT
}

@Composable
fun rememberNotebookWindowClass(): NotebookWindowClass
```

- 读取 `LocalConfiguration.current.screenWidthDp / screenHeightDp`。
- 多窗口、分屏、自由窗口下反映应用实际分到的窗口。
- 不使用物理英寸、`xdpi/ydpi`、设备型号。
- 不单独使用 `smallestScreenWidthDp` 判定。
- 不引入 `material3-window-size-class`；二分类一个断点，自有纯函数更轻。

### S3.2 内联尺寸纯函数

新文件：`app/src/main/java/com/lingji/app/ui/components/InlineImageSizing.kt`

```kotlin
fun computeInlineImageSize(
    imageWidthPx: Int,
    imageHeightPx: Int,
    maxWidth: Dp,
    viewportHeight: Dp,
    windowClass: NotebookWindowClass,
    isWindowLandscape: Boolean
): DpSize
```

规则：

- `EXPANDED`：`h = min(maxWidth / aspect, viewportHeight * 0.85f)`，`w = h * aspect`，居中。
- `COMPACT` 且窗口横向：
  - `aspect >= 1`：同上 contain。
  - `aspect < 1`：`w = maxWidth`，`h = maxWidth / aspect`，fit-width。
- `COMPACT` 且窗口竖向：全部 fit-width。
- `0.85f` 为标题、上下 padding 和呼吸空间预留，编辑态与预览态共用该常量。
- 解码后的图片使用精确计算尺寸，不再强制 `coerceAtLeast(120.dp)`，避免超宽横图被最小高度撑破容器；120dp 仅用于加载占位和错误态。

### S3.3 视口来源

`ImageCard` 位于 `verticalScroll` 内，自身 `maxHeight` 可能是无限约束。禁止在 `ImageCard` 内部读自己的 `maxHeight` 作为屏幕可视高度。

正确来源：

- `NotebookPageEditor.kt` 外层 `BoxWithConstraints`（约 253 行）的有限 `maxWidth/maxHeight`。
- 或正文滚动视口 `onGloballyPositioned` 测得的实际高度。
- 将有限视口尺寸作为参数传入 `ImageCard`。

### S3.4 `NotebookPageEditor.kt` 改动

- `ImageCard` 签名增加：
  - `maxContentWidth: Dp`
  - `viewportHeight: Dp`
  - `windowClass: NotebookWindowClass`
  - `isWindowLandscape: Boolean`
  - `onImageClick: ((url: String, ordinal: Int) -> Unit)?`
- 内部调用 `computeInlineImageSize`，`Image` 改为 `Modifier.size(w, h)` 居中。
- 外层 Box 加 `clickable` 进入查看器；右上角删除 `IconButton` 保持在上层，先消费点击，不冲突。
- `ordinal` 为该图片在 `segments` 中是第几个 `PageSegment.Image`，用于重建后定位，不保存 Base64 大字符串。
- 加载占位保持 120dp；解码失败显示错误占位。
- 图片 `contentDescription` 改为“笔记图片，点击查看大图”一类可访问文案，不再复用删除按钮文案。

### S3.5 解码抽取

新文件：`app/src/main/java/com/lingji/app/ui/components/Base64ImageDecoding.kt`

- 将 `NotebookPageEditor.kt` 中 private 的 `decodeBase64Image` / `calculateInSampleSize` 迁出。
- 增加 `maxDimension` 参数：
  - 内联卡片：720px，保持现有内存策略。
  - 全屏查看器：1920px。由于导入源最长边 960px，等于全分辨率解码，单图约 4MB，放大时不额外糊。
- 不做全局大图缓存，避免 Base64 笔记页内存膨胀；按组件生命周期解码和释放。

## [S4] 全屏图片查看器

新文件：`app/src/main/java/com/lingji/app/ui/components/ImageViewer.kt`

### S4.1 状态与 Saver

```kotlin
data class ViewerRequest(
    val pageId: String,
    val imageOrdinal: Int
)

class ImageViewerState {
    var request: ViewerRequest?
    var scale: Float
    var offset: Offset
}
```

关键约束：**绝不把 Base64 data URI 放进 `rememberSaveable` / Bundle**。单图 URI 可达 1MB+，折叠重建时可能触发 `TransactionTooLargeException`。

恢复方式：

- Saver 只保存 `pageId + imageOrdinal + scale + offset`。
- 重组后从 `pages` 中按与 `parsePageContent` 一致的规则找到第 N 个图片段，重新取 URI。
- 页面或图片已删除时静默关闭查看器。
- Bitmap 不保存，重新 IO 解码。

### S4.2 Host 与 Dialog

`ImageViewerHost(state, pages)` 由 `NotebookSubjectScreen` 渲染。

- `request != null` 时弹全屏 `Dialog`：
  - `DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)`
  - 返回键 / Esc 关闭。
  - 不做点击外部关闭，避免误触。
- 打开时 `focusManager.clearFocus()` 收起 IME，避免 Dialog 窗口与 `adjustResize` 拉扯。
- 内容：黑底 Box + `BoxWithConstraints` 取容器尺寸 → IO 解码 → contain 基准尺寸布局 → `graphicsLayer` 应用缩放和平移。
- 关闭按钮位于右上，放在 `safeDrawing` insets 内。
- 单击图片切换按钮显隐；双击复位。
- 不写死铰链、刘海、圆角尺寸，全部走 insets。

### S4.3 几何纯函数

放 `ImageViewer.kt` 或独立 `ImageViewerMath.kt`，必须可 JVM 单测。

```kotlin
fun zoomAt(
    scale: Float,
    offset: Offset,
    anchorPx: Offset,
    zoomFactor: Float,
    containerSize: IntSize,
    baseSize: IntSize
): Pair<Float, Offset>

fun clampOffset(
    scale: Float,
    offset: Offset,
    containerSize: IntSize,
    baseSize: IntSize
): Offset
```

定义：

- `baseSize`：当前容器下 contain 完整适配尺寸。
- `scale`：相对 contain，`1f..6f`。
- `offset`：图片中心相对容器中心的平移，px。
- `anchorPx`：指针位置减容器中心。

锚点缩放：

```text
newScale = (scale * factor).coerceIn(1f, 6f)
k = newScale / scale
offset' = (offset - anchor) * k + anchor
offset' = clampOffset(newScale, offset', container, base)
```

边界钳制：

```text
maxX = max(0, (baseWidth * scale - containerWidth) / 2)
maxY = max(0, (baseHeight * scale - containerHeight) / 2)
offset.x ∈ [-maxX, maxX]
offset.y ∈ [-maxY, maxY]
scale == 1 时 offset = 0
```

窗口尺寸变化：

- `LaunchedEffect(containerSize)` 中保持 `scale`，重新计算 `baseSize`，再 `clampOffset`。
- `scale == 1` 时自动重新 contain，因为基准尺寸按新容器计算。
- 已放大时保留相对倍率，offset 按新边界钳制；原本居中则保持居中。

### S4.4 手势装配

同一个 Image 容器上，Modifier 顺序固定：

```kotlin
Modifier
    .pointerInput(Unit) {
        // ① 滚轮缩放：Ctrl+滚轮必须支持；普通滚轮也缩放，符合桌面看图习惯
        // event.type == Scroll -> factor = exp(-scrollDelta.y * k)
        // anchor = change.position - containerCenter
        // zoomAt(...) + change.consume()
    }
    .transformable(state) {
        // ② 双指缩放、单指拖动；鼠标左键拖动预期同样生效
        // 手势写入用 snapTo，并 clampOffset
    }
    .pointerInput(Unit) {
        // ③ 双击复位 + 单击切换按钮显隐
        detectTapGestures(
            onDoubleTap = { animateTo(1f, Offset.Zero) },
            onTap = { toggleControls() }
        )
    }
```

- `transformable` 对鼠标主键拖动预期生效；P0 真机验证。若不生效，再加显式 `PointerButton.Primary` / `PointerType.Mouse` drag 兜底。
- ③ 放在 ② 之后：`transformable` 超过 slop 才消费 move，双击检测不受影响。
- 复位动画用 `Animatable`；手势写入 `snapTo`，双击 `animateTo`，协程内互斥取消。
- 每次缩放/平移后必须 `clampOffset`。
- Dialog 独立窗口 + 事件 consume，避免滚轮穿透到底层编辑器。

## [S5] 编辑态与预览态统一进入查看器

入口参数显式传递，不用 CompositionLocal。

### S5.1 编辑态

- `NotebookSubjectScreen` 创建 `rememberImageViewerState()`。
- 传 `onImageClick = { url, ordinal -> viewerState.open(currentPageId, ordinal) }`。
- `NotebookEditorArea` 三个分支统一透传 `onImageClick` 到 `NotebookPageEditor`。
- `NotebookPageEditor` 编辑态 `ImageCard` 点击打开查看器。
- `NotebookSubjectScreen` 渲染 `ImageViewerHost(viewerState, pages)`。

### S5.2 预览态

`MarkdownView.kt` 保持向后兼容，新增可选参数：

```kotlin
onImageClick: ((url: String, ordinal: Int) -> Unit)? = null
maxImageHeightPx: Int? = null
```

其他调用点不传即无行为变化。

点击命中方案：

1. `AndroidView` factory 中给 TextView 设 `setOnTouchListener` + `GestureDetector.onSingleTapConfirmed`。
2. ACTION_UP 时用 `layout.getOffsetForHorizontal(line, x)` 取文本 offset。
3. `spanned.getSpans(offset, offset, AsyncDrawableSpan::class.java)`。
4. 校验触点落在 `span.drawable.bounds` 内。
5. 命中则回调 `span.drawable.destination` 和该 span 在全文 `AsyncDrawableSpan` 中的序号。
6. 非命中返回 false，不影响链接点击与文本选择。

Markwon 4.6.2 已核实公开接口：

- `AsyncDrawableSpan.getDrawable()`
- `AsyncDrawable.getDestination()`
- `ImageSizeResolver` / `ImageSizeResolverDef`
- `MarkwonConfiguration.Builder.imageSizeResolver(...)`

预览尺寸：

- 新增内部 `ImageSizeResolverDef` 子类，在 Markwon 默认宽度适配基础上按 `maxImageHeightPx` 等比限高。
- 通过 `AbstractMarkwonPlugin.configureConfiguration { it.imageSizeResolver(...) }` 安装。
- `NotebookPageEditor` 预览分支把外层视口高 × 同一 `0.85f` 系数传入。
- 编辑态与预览态共用 `InlineImageSizing` 常量，保证两态视觉一致。

风险兜底：

- 若真机命中不稳（异步 drawable 尚未 attach、bounds 为空），退路是自定义 `AbstractMarkwonPlugin.afterSetText` 给图片 span 包 `ClickableSpan`。
- 该备选只在实测失败时启用，不先做。

明确不做：

- 不把预览态迁移到 Compose 图片渲染。
- 不替换 Markwon。
- 不改 chat 等其他 `MarkdownView` 调用点。

## [S6] 鼠标横向翻页

新文件：`app/src/main/java/com/lingji/app/ui/components/MouseWheelPaging.kt`

### S6.1 纯逻辑核

```kotlin
class WheelPageAccumulator(
    thresholdPx: Float,
    cooldownMs: Long = 350
) {
    fun onScroll(
        deltaX: Float,
        deltaY: Float,
        shiftPressed: Boolean,
        nowMs: Long
    ): Int // -1 / 0 / +1
}

fun Modifier.mouseWheelPageTurn(
    enabled: Boolean,
    onTurnPage: (Int) -> Unit
): Modifier
```

规则：

- 触发条件：
  - `abs(scrollDelta.x) > abs(scrollDelta.y)`：触控板横滑 / 水平滚轮。
  - 或 `isShiftPressed && scrollDelta.y != 0`：Shift+纵向滚轮。
- 纯纵向滚轮永远不消费、不触发；编辑器纵向滚动和现有“滚轮清焦点”逻辑原样保留。
- 阈值使用密度换算：`48.dp.toPx()`，不写死 48px。
- 累积过阈值输出一次 ±1，进入冷却，覆盖 `animateScrollToPage` 时长。
- 冷却期内丢弃同向事件，防触控板惯性连翻。
- 方向反转或空闲 >200ms 清空累积。
- 首/末页由调用方判断；已在边界时不消费事件。
- `NONE` 模式 `enabled = false`，尊重用户设置。

### S6.2 挂载位置

`NotebookEditorArea.kt` 中包裹两个 `HorizontalPager` 的 Modifier：

- 使用 `PointerEventPass.Initial`。
- 只消费判定为横向翻页的事件。
- 翻页动作：`scope.launch { pagerState.animateScrollToPage(target) }`。
- 因为已消费，Pager 自身 scrollable 不会二次响应。

模式映射：

- `TOGGLE_PREVIEW`：±1 即编辑 ↔ 预览，沿用现有双向同步。
- `CHANGE_PAGE`：±1 翻页。
- `NONE`：不启用。

### S6.3 P0 必做验证

Compose 1.7 的 scrollable / Pager 是否已内建：

- 鼠标左键拖动翻页。
- 水平滚轮翻页。
- Shift+滚轮 → 横向滚动。

若已内建且 Pager 正确响应，则删掉对应自研分支，只保留必要的累积 + 冷却，避免双通道。

### S6.4 冲突清单

| 冲突 | 处理 |
|---|---|
| ImageCard 点击 vs 页面纵向拖动 | `clickable` 自带 slop，拖动不触发点击 |
| 删除按钮 vs 图片点击 | IconButton 在上层先消费 |
| 查看器滚轮 vs 底层滚动 | Dialog 独立窗口 + consume |
| 双击 vs transformable 拖动 | Modifier 顺序 + slop 区分 |
| 横向翻页 vs Pager 内建横向滚轮 | Initial pass 消费 + 冷却锁 |
| 查看器打开 vs 光标跟随 | 打开时 clearFocus，现有失焦路径停止光标跟随 |
| 折叠视口变化 vs 光标跟随 | 已有 `viewportGeometryStable` 防抖，列入回归 |

## [S7] 折叠 / 旋转 / 分屏状态保持

不声明 `configChanges`，避免影响全 App 资源/密度/uiMode 重建语义，也避免干扰 `MainActivity` 分享 Intent 的 `savedInstanceState` 判断。

精准补齐缺口：

1. `currentPageId`
   - `NotebookSubjectScreen.kt` 中改为 `rememberSaveable(subject.id)` 初始化。
   - DB `lastOpenedPageId` 作为无 saveable 时的兜底。
   - 消除“最后一次翻页尚未落库”的竞态窗口。

2. `isPreview`
   - 当前 `editorHostState = rememberNotebookPageEditorHostState()` 是纯 remember，重建即丢。
   - 在 `NotebookSubjectScreen` 增加 `var savedIsPreview by rememberSaveable { mutableStateOf(false) }`。
   - `editorHostState.isPreview` 初始化自它，现有同步逻辑回写。
   - `NotebookEditorArea` 的 `rememberPagerState(initialPage = if (isPreview) 1 else 0)` 随之恢复。

3. 查看器
   - `ImageViewerState` 走 Saver：`pageId + ordinal + scale + offset`。
   - 重建后重取 URI、重解码、按新容器 clamp。

4. 滚动位置与 Pager 页码
   - `rememberScrollState()` 和 `rememberPagerState()` 内部已是 saveable 实现。
   - 第一阶段不动；P0 真机确认逐页恢复符合预期。

5. Manifest
   - target 34 默认支持 resizeable，不必显式声明。
   - 不锁 orientation。

## [S8] 依赖决策

零新增依赖。

| 候选 | 决策 | 理由 |
|---|---|---|
| `material3-window-size-class` | 不引入 | 二分类自写纯函数即可，避免 Material3 1.2.0 版本对齐成本 |
| `androidx.window` | 第一阶段不引入 | `safeDrawing` insets 已够；后续避开折痕/桌面姿态再独立评估 |
| 第三方 zoomable 图片库 | 不引入 | `transformable` + 自有几何核覆盖需求，库对 Ctrl+滚轮锚点缩放支持普遍不佳 |
| Coil AsyncImage | 不用于查看器 | 现有 BitmapFactory 路径足够，避免为单图引入新栈 |

## [S9] 分阶段实施

| 阶段 | 内容 | 涉及文件 | 退出标准 |
|---|---|---|---|
| P0 验证 | 18 Fold 外/内屏、平板横屏/分屏读窗口 dp；验证 Pager 鼠标左键拖动、水平滚轮、Shift+滚轮现状 | 无代码修改或仅临时调试日志 | 600dp 断点确认；Pager 内建行为清单落定 |
| P1 内联尺寸 | 窗口分类、尺寸纯函数、解码抽取；改 ImageCard 与外层传参 | `NotebookWindowSize.kt`、`InlineImageSizing.kt`、`Base64ImageDecoding.kt`、`NotebookPageEditor.kt` | 手机横屏横图完整可见；竖屏零回归；单测过 |
| P2 查看器（编辑态） | State/Saver/Host/几何核；编辑态接线 | `ImageViewer.kt`、`NotebookEditorArea.kt`、`NotebookSubjectScreen.kt` | 双指缩放拖动、Ctrl+滚轮锚点缩放、左键拖动、双击复位、边界钳制通过 |
| P3 预览态接入 | MarkdownView 点击命中 + 限高；预览分支传视口高 | `MarkdownView.kt`、`NotebookPageEditor.kt` | 预览图片限高与编辑态一致；点击进查看器；其他调用点无变化 |
| P4 鼠标翻页 | 滚轮累积器 + Modifier；按 P0 结论裁剪 Shift 分支 | `MouseWheelPaging.kt`、`NotebookEditorArea.kt` | 惯性不连翻；纵向滚轮不受影响；NONE 不翻页 |
| P5 状态保持 | currentPageId / isPreview / 查看器 saveable；折叠/旋转/分屏回归 | `NotebookSubjectScreen.kt` | 验收矩阵全绿 |

依赖关系：

- P1 是 P2 的解码抽取前置。
- P3 依赖 P2 查看器。
- P4 独立，但依赖 P0 结论。
- P5 贯穿最后回归。

每次代码修改后执行：

```bash
./gradlew :app:compileDebugKotlin
./gradlew :app:testDebugUnitTest
```

有可用设备时同步：

```bash
./gradlew :app:installDebug
```

## [S10] 测试与验收

### S10.1 JVM 单元测试

照现有 `ArrowKeyCursorBehaviorTest` / `Codec82Test` 惯例，拆纯函数：

- `classifyNotebookWindow`：600 边界、分屏窄窗、横竖切换。
- `computeInlineImageSize`：横图/竖图/方图 × COMPACT横/COMPACT竖/EXPANDED × 极矮视口。
- `zoomAt` / `clampOffset`：锚点缩放后指针下图像点不动；scale=1 归零；各轴余量；窗口 resize。
- `WheelPageAccumulator`：阈值、冷却、方向反转、纵向滚轮永不触发、边界不消费。

### S10.2 真机矩阵

设备：小米 18 Fold 外屏/内屏、平板、普通手机；平板分屏/自由窗口。

1. 横屏编辑态：横图一屏完整、居中留白；竖图手机横屏 fit-width，内屏/平板 contain。
2. 查看器：双指缩放拖动、Ctrl+滚轮以指针为锚、左键拖动、双击回 contain、Esc/返回关闭。
3. 鼠标翻页：触控板横滑一次一页；Shift+滚轮一次一页；纵向滚轮仍滚编辑器且清焦点行为不变。
4. 折叠/展开/旋转/进出分屏：当前页、编辑/预览态、滚动位置、查看器（含已放大态）保持；无 `TransactionTooLargeException`。
5. 回归：删除图片按钮、撤销/重做、IME 弹收滚动恢复、光标跟随不抖、TOGGLE_PREVIEW 双向同步、预览态链接点击与文本选择。
6. insets：查看器按钮不被刘海/圆角/手势条遮挡。

### S10.3 无法真机时的降级

- 600dp 断点标记为 provisional。
- Pager 内建鼠标行为标记为未验证。
- 先完成纯函数单测和编译，真机项留到设备可用时补。

## [S11] 关键风险

1. **Bundle 存大 URI 崩溃**：Saver 只存 pageId + ordinal + 3 个 float；代码评审重点盯。
2. **Pager 双通道翻页**：P0 必须先验证 Compose 1.7 内建行为，再定 Initial pass 消费策略。
3. **Markwon span 命中不稳**：异步 drawable 未 attach 时 bounds 可能为空；备有 ClickableSpan 包装兜底。
4. **600dp 在 18 Fold 内屏实际值未测**：若落在 580–620 区间，可能微调常量；分类函数是纯函数，改动成本低。
5. **Dialog + edge-to-edge + IME**：打开查看器前强制 clearFocus 收 IME，查看器内不出现文本输入。
6. **光标跟随对折叠视口突变的反应**：已有防抖，但必须进回归矩阵。
7. **查看器清晰度受导入 960px 限制**：放大 6x 可能看到源分辨率上限；本任务不改导入策略，后续可独立评估。

## [S12] 明确不做

- 不读物理英寸 / xdpi，不写小米机型特判。
- 不识别铰链 FoldingFeature。
- 不统一编辑/预览底层渲染路径，不换 Markwon。
- 不做查看器内多图左右滑画廊。
- 不做双击“放大到 2x”第二态。
- 不做缩放倍率设置项。
- 不自研鼠标左键拖动翻页，除非 P0 证明 Pager 不支持。
- 不加全局 `configChanges`。
- 不引入任何新依赖。