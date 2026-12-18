# 横屏图片、鼠标交互与折叠屏适配调研记录

- 记录日期：2026-11-29
- 项目：灵记 LingBook Android
- 记录性质：会话调研与问题交接，不是最终实施方案
- 本次状态：只读调研，未修改代码，未编译，未实机验证

## 1. 用户提出的问题

### 1.1 横屏图片显示异常

用户提供了一张应用截图，页面标题为“概率论大题小光版”，当前为第 1/3 页的编辑状态。页面中插入了一张横向手写笔记照片。

用户反馈：

- 横屏状态下，一张图片只能看到一半不到。
- 图片整体显示得过大，不适合阅读。

附件截图：

- 路径：`C:\Users\Administrator\.qoder-cn\tmp\I--LingBook-Andriod-Ling\images\fce5c3df-f7e8-8d8e-89d3-5b44f69f5e41\7186a1fd9cb5ea0cf9c37e956f92accb59ee5fb43f33cd2b0a277d3c600a8814.jpeg`
- 截图文件尺寸：1792 × 1197
- 注意：这是应用截图尺寸，不是笔记中所插入照片的原始尺寸。

### 1.2 增加鼠标支持

用户要求：

- 支持鼠标左右滑动；目前识别不到。
- 全屏图片支持 `Ctrl + 滚轮` 缩放。
- 全屏图片支持拖动。
- 全屏图片支持双击复位。

### 1.3 手机横屏与平板横屏采用不同图片策略

用户提出：

- 普通手机横屏和平板横屏需要的表现可能不同。
- 平板横屏中，即使把竖向图片完整显示，通常也不会太小。
- 手机横屏中，竖向图片若完整显示，可能会看不清。
- 希望区分这两种情况。
- 询问是否可以获取设备物理宽高。

### 1.4 优先考虑折叠屏和平板

用户说明：

- 自己有一台折叠屏和一台平板，会优先考虑这两类设备。
- 手机型号为小米 18 Fold，要求查询其内外屏参数。
- 希望了解前述方案对折叠屏的适配情况。

## 2. 当前代码调查结果

### 2.1 编辑态图片的尺寸计算

核心文件：

- `app/src/main/java/com/lingji/app/ui/components/NotebookPageEditor.kt`

关键位置：

- `BoxWithConstraints`：约 253–285 行
- 正文纵向滚动区域：约 407–431 行
- 图片段调用 `ImageCard`：约 549–570 行
- `ImageCard`：约 626–679 行
- Base64 图片解码：约 681–706 行

当前编辑态图片逻辑：

```kotlin
val aspectRatio = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(0.001f)
val targetHeight = (maxWidth / aspectRatio).coerceAtLeast(120.dp)
Image(
    bitmap = bmp.asImageBitmap(),
    contentDescription = stringResource(R.string.cd_remove_image),
    modifier = Modifier
        .fillMaxWidth()
        .height(targetHeight),
    contentScale = ContentScale.Fit
)
```

结论：

- 图片高度只根据容器宽度和图片宽高比计算。
- 实际效果接近 `fit-width`，不是同时适配宽和高的 `contain`。
- `ContentScale.Fit` 本身不会横向裁切图片。
- 横屏时可用宽度增加，图片按更大的宽度重新计算高度，因此图中文字同步变大。
- 横屏时可视高度减少，图片高度却继续随宽度增加，导致首屏只能看到图片上部，其余内容需要纵向滚动。
- 当前只有页面级纵向滚动，没有图片级缩放、平移或图片查看器。

### 2.2 为什么不能直接读取图片组件高度作为上限

`ImageCard` 位于 `verticalScroll` 内，内部纵向约束可能是无限的。

因此：

- 不能简单使用 `ImageCard` 自己的 `BoxWithConstraints.maxHeight` 作为“屏幕可视高度”。
- 若后续需要限制图片完整显示高度，应从外层编辑器的有限约束或实际窗口尺寸派生。

### 2.3 编辑态与预览态是两条渲染路径

编辑态：

- `NotebookPageEditor.kt`
- 文本和 Data URI Markdown 图片被解析成独立段。
- 图片段进入自定义 `ImageCard`。

预览态：

- `app/src/main/java/com/lingji/app/ui/components/MarkdownView.kt`
- 使用 Markwon 的 `ImagesPlugin` 和 `DataUriSchemeHandler`。
- 应用层没有设置图片显示宽高、`ContentScale`、缩放手势或拖动。
- 预览态图片与编辑态图片不是同一套渲染组件。

影响：

- 只修改 `ImageCard` 不会影响预览态图片。
- 若要求预览态也支持完整适配或点击进入查看器，需要额外处理 Markwon/TextView 图片路径。

### 2.4 图片导入和解码限制

文件：

- `app/src/main/java/com/lingji/app/ui/components/PageImagePicker.kt`

当前行为：

- 导入图片保持宽高比。
- 最长边限制为 960px。
- 使用 PNG 无损压缩。
- 保存为 Base64 Data URI。
- `NotebookPageEditor.kt` 显示图片时，最长边采样到约 720px。

这些是分辨率/内存策略，不是横屏显示过大的直接原因。

### 2.5 翻页与编辑/预览切换

文件：

- `app/src/main/java/com/lingji/app/ui/screens/notebook/NotebookEditorArea.kt`
- `app/src/main/java/com/lingji/app/domain/model/Models.kt`

设置枚举：

```kotlin
enum class HorizontalSwipeAction { NONE, TOGGLE_PREVIEW, CHANGE_PAGE }
```

默认值：

```kotlin
val horizontalSwipeAction: HorizontalSwipeAction = HorizontalSwipeAction.TOGGLE_PREVIEW
```

当前实现：

- `TOGGLE_PREVIEW`：使用页数为 2 的 `HorizontalPager`，在编辑和预览之间切换。
- `CHANGE_PAGE`：使用页数为笔记页数量的 `HorizontalPager` 翻页。
- `NONE`：直接显示编辑器，不创建 Pager。
- Pager 当前页与外部预览状态或当前页面 ID 双向同步。

### 2.6 现有滚轮处理

`NotebookPageEditor.kt` 已有 `PointerEventType.Scroll` 监听，但只做两件事：

- 标记用户在输入法显示期间主动滚动。
- 清除焦点，避免光标保持机制与滚轮滚动冲突。

当前代码没有：

- 显式判断鼠标类型。
- 处理鼠标主键拖动。
- 处理水平滚轮或触控板横滑。
- 处理 `Shift + 滚轮`。
- 消费横向滚动用于翻页。

### 2.7 现有鼠标与图片查看能力

全项目调查结果：

- 没有自定义 `PointerButton` / 鼠标按钮处理。
- 没有 `PointerType.Mouse` 判断。
- 没有 `transformable` 或 `detectTransformGestures`。
- 没有全屏图片查看器。
- `HomeChatSheet.kt` 有通用横向拖拽检测，但不是鼠标专用翻页实现。
- `HomeChatSheet.kt` 的聊天图片只是 64dp 缩略图，不是图片查看器。

### 2.8 横竖屏与窗口配置

文件：

- `app/src/main/AndroidManifest.xml`

当前 `MainActivity`：

- 没有锁定 `screenOrientation`。
- 没有显式声明 `resizeableActivity`。
- 没有显式声明 `configChanges`。
- `windowSoftInputMode="adjustResize"`。

现代 Android 默认支持多窗口/尺寸变化，但折叠、旋转、分屏或窗口缩放时可能触发 Activity 重建，需要在后续方案中考虑状态保存。

### 2.9 当前依赖版本

文件：

- `gradle/libs.versions.toml`
- `app/build.gradle.kts`

关键版本：

- Compose BOM：`2024.10.00`
- 对应 Compose UI/Foundation：约 `1.7.4`
- Material3：单独固定为 `1.2.0`
- Kotlin：`1.9.24`
- minSdk：`26`
- targetSdk / compileSdk：`34`

当前项目没有引入：

- `material3-window-size-class`
- `androidx.window`

## 3. 小米 18 Fold 官方参数

查询日期：2026-11-29。

根据小米官方产品页：

| 项目 | 参数 |
|---|---|
| 外屏尺寸 | 5.38 英寸 |
| 外屏分辨率 | 1712 × 1168 |
| 外屏比例 | 约 1.47:1 |
| 内屏尺寸 | 7.58 英寸 |
| 内屏分辨率 | 2364 × 1672 |
| 内屏比例 | 约 1.41:1，接近 √2 / A4 比例 |
| 展开厚度 | 5.02mm |
| 闭合厚度 | 10.68mm |

关键观察：

- 内外屏本身都偏横向。
- 不能简单使用“竖屏=手机、横屏=平板”的分类方式。
- 内屏更接近平板级横向显示空间。
- 外屏更接近紧凑型手机窗口。

## 4. 关于物理宽高与设备分类的调研

### 4.1 物理宽高可以获取，但不适合作为主要判据

Android 可以取得：

- 屏幕像素宽高。
- `xdpi` / `ydpi`。
- 逻辑密度 density。
- 显示指标 DisplayMetrics。

理论上可以估算物理英寸，例如：

```kotlin
val widthInches = displayMetrics.widthPixels / displayMetrics.xdpi
```

但不建议用它决定图片布局，原因包括：

- `xdpi` / `ydpi` 可能受厂商标称值、密度分档和系统实现影响。
- 系统显示缩放会改变逻辑 dp，而不一定改变面板物理尺寸。
- 折叠屏有内外两块尺寸不同的屏幕，单一物理宽高没有稳定意义。
- 分屏、自由窗口和外部显示器场景下，物理屏幕大不代表应用分到的空间大。

### 4.2 Android 官方建议

Android 官方自适应布局文档明确建议：

- 避免使用物理硬件数值决定布局。
- 根据应用当前实际分到的窗口空间进行布局决策。
- 窗口大小类别反映应用窗口，不是 `isTablet` 类型判断。
- 折叠屏、分屏、自由窗口和 ChromeOS 窗口都可能使应用窗口尺寸与设备屏幕尺寸不同。

### 4.3 讨论中提到的两个指标

#### 设备类别指标

```kotlin
val isTabletLike = LocalConfiguration.current.smallestScreenWidthDp >= 600
```

特点：

- 常用于区分手机和小平板。
- 不随普通横竖屏旋转变化。

局限：

- 对折叠屏不能单独作为图片行为的最终依据。
- 内外屏、分屏和窗口变化需要结合实际窗口判断。

#### 当前窗口指标

讨论中给出的示例：

```kotlin
val configuration = LocalConfiguration.current
val windowShortSideDp = minOf(
    configuration.screenWidthDp,
    configuration.screenHeightDp
)
val roomyWindow = windowShortSideDp >= 600
```

特点：

- 反映当前应用窗口的短边。
- 旋转、折叠、展开、分屏和自由窗口变化时可以随之改变。
- 更适合决定当前应采用“手机式”还是“平板式”布局。

注意：

- 600dp 是讨论中的断点，不是已经在真机上验证的最终阈值。
- 小米 18 Fold 内屏是否跨过该断点，应以设备实际 `Configuration` 返回值为准。

## 5. 会话中讨论过的方向（尚未定案）

以下内容只是讨论记录，不代表已经确认或已经实施。

### 5.1 横屏图片显示

讨论过：

- 横屏默认完整显示整张图片。
- 同时根据图片宽高和编辑器可视区域计算尺寸。
- 图片居中，两侧允许留白。
- 竖屏保持当前按宽度显示。
- 点击图片进入全屏查看。
- 全屏默认完整适配，再允许缩放和拖动。

讨论中还指出：

- 如果只做“完整显示”，竖向图片在手机横屏下可能变得过小。
- 因此手机横屏和平板横屏可能需要不同策略。

### 5.2 全屏图片交互

讨论过：

- 使用全屏 `Dialog`。
- `Ctrl + 滚轮` 以鼠标位置为中心缩放。
- 鼠标左键拖动。
- 双击复位。
- 触屏双指缩放和拖动。
- 缩放后限制拖动边界。

尚未确定：

- 缩放范围。
- 默认是否完整适配。
- 双击是回到 1x，还是回到“完整适配”。
- 编辑态和预览态是否都支持进入全屏。

### 5.3 鼠标翻页

讨论过支持：

- 水平滚轮/触控板横滑。
- `Shift + 滚轮`。
- 鼠标左键横向拖动。

需要避免：

- 抢占普通纵向滚轮，纵向滚动应继续用于编辑器。
- 一次触控板惯性滑动连续翻多页。
- 自定义手势与 `HorizontalPager` 自带鼠标行为重复翻页。
- 到首页或末页时无意义消费事件。

尚未确定：

- “鼠标左右滑动”具体指水平滚轮、触控板横滑，还是鼠标左键拖动。
- 是否三种都支持。
- 翻页阈值和动画锁的具体规则。

### 5.4 手机/平板/折叠屏图片策略

讨论中出现过一张策略表：

| 场景 | 讨论中的默认表现 |
|---|---|
| 竖屏 | 保持当前按宽度显示 |
| 横屏且短边 ≥600dp | 横向、竖向图片都尽量完整适配 |
| 横屏且短边 <600dp | 横向/方形图片完整适配；竖向图片按宽度放大，允许纵向滚动 |
| 全屏查看 | 先完整显示，再允许缩放和拖动 |

针对小米 18 Fold 的预期：

| 状态 | 讨论中的预期 |
|---|---|
| 外屏 | 紧凑窗口，按普通手机处理 |
| 内屏 | 大窗口，按平板处理 |
| 平板横屏 | 大窗口，按平板处理 |
| 平板分屏或自由窗口缩小 | 根据当前窗口短边自动切换 |

这些预期需要真机测量和视觉验证。

### 5.5 折叠屏状态保持

讨论过：

- 折叠/展开时保留当前页。
- 保留编辑/预览模式。
- 保留滚动位置。
- 全屏图片已放大时，尽量保留缩放级别，并按新窗口重新限制拖动边界。
- 完整适配状态下，按新窗口重新计算适配尺寸。

### 5.6 铰链与安全区域

讨论过：

- 使用系统 `safeDrawing` 等 inset。
- 不给小米机型写死铰链尺寸。
- 第一阶段可以不专门识别铰链。
- 如果后续需要避开折痕或支持特殊折叠姿态，再考虑引入 Jetpack WindowManager 获取 `FoldingFeature`。

## 6. 尚未定下来的决策点

新会话拟定方案时，需要优先确认：

1. 普通手机横屏下，竖向图片默认是“完整缩小显示”还是“按宽度放大 + 滚动查看局部”。
2. 全屏图片默认状态和双击复位的定义。
3. 鼠标左右翻页具体支持哪些输入方式。
4. 全屏图片入口是否只覆盖编辑态，还是同时覆盖 Markwon 预览态。
5. 是否采用 600dp 作为当前窗口短边断点，以及小米 18 Fold 内屏真机实测值。
6. 折叠/展开时，图片缩放和平移是保留还是重置。
7. 是否需要引入 `androidx.window` 来处理铰链和折叠姿态。
8. 是否需要处理 Activity 重建，确保折叠、旋转和分屏时状态不丢失。

## 7. 建议的后续验证清单

本条目只是待验证事项，不构成实施承诺。

- 在小米 18 Fold 外屏读取 `screenWidthDp`、`screenHeightDp`、`smallestScreenWidthDp`。
- 在小米 18 Fold 内屏重复读取上述值。
- 在平板横屏、平板分屏和自由窗口下读取窗口尺寸。
- 检查现有 `HorizontalPager` 是否已经响应鼠标主键拖动或水平滚轮，避免重复实现。
- 验证纵向滚轮仍能正常滚动编辑器。
- 验证折叠/展开后页面、编辑模式、滚动位置和全屏图片状态。
- 验证铰链、刘海、圆角和系统栏区域没有遮挡图片或操作按钮。
- 验证预览态图片是否需要单独接入全屏查看器。

## 8. 本次会话结论

- 横屏图片过大的直接原因是编辑态图片按容器宽度撑满，而不是按宽高完整适配。
- 当前没有图片级缩放、平移或全屏查看器。
- 当前没有完整的鼠标左右翻页支持。
- 编辑态和预览态图片是两套渲染路径。
- 对小米 18 Fold 这类横向折叠设备，应按当前应用窗口空间适配，而不是简单按设备型号或横竖屏分类。
- 物理屏幕尺寸可以作为参考资料，但不适合作为图片布局的主要判据。
- 方案尚未定案，本文用于在新会话中继续讨论。

## 9. 资料来源

### 设备参数

- [小米官方：Xiaomi 18 Fold](https://www.mi.com/prod/xiaomi-18-fold)
- [小米商城：Xiaomi 18 Fold 商品页](https://m.mi.com/commodity/detail/25299)

### Android 自适应布局与折叠屏

- [Android Developers：支持不同的屏幕尺寸](https://developer.android.com/develop/ui/compose/layouts/adaptive/support-different-display-sizes?hl=zh-cn)
- [Android Developers：使用窗口大小类别](https://developer.android.com/develop/ui/compose/layouts/adaptive/use-window-size-classes?hl=zh-cn)
- [Android Developers：让应用适配折叠屏](https://developer.android.com/develop/ui/compose/layouts/adaptive/foldables/make-your-app-fold-aware?hl=zh-cn)
- [Android Developers：支持三折叠设备和横向折叠设备](https://developer.android.com/develop/ui/compose/layouts/adaptive/foldables/trifolds-and-landscape-foldables?hl=zh-cn)
