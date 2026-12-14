# 灵记 Lingji — Agent 工作规范

## 供应商适配规范（LLM Provider）

本项目已对 LLM 供应商做插件化解耦。新增或修改供应商时，**必须**遵循以下规范，禁止把供应商特有逻辑直接写进 `SettingsScreen.kt` 或 `LLMService.kt`。

### 核心原则

- **开闭原则**：新增供应商以“新增文件 + 注册一行”为主，不修改现有供应商文件。
- **单一职责**：每个供应商的配置、请求策略、设置页 UI 各自独立。
- **最小侵入**：`SettingsScreen.kt`、`LLMService.kt`、`Models.kt` 属于公共文件，尽量不动。

### 目录结构

```
app/src/main/java/com/lingji/app/domain/provider/       # 供应商配置
app/src/main/java/com/lingji/app/data/remote/strategy/  # 请求策略
app/src/main/java/com/lingji/app/ui/settings/           # 设置页 UI
```

### 新增供应商步骤

以新增 `NewProvider` 为例：

#### 1. 添加供应商配置

新建 `app/src/main/java/com/lingji/app/domain/provider/newprovider/NewProviderConfig.kt`：

```kotlin
package com.lingji.app.domain.provider.newprovider

import com.lingji.app.R
import com.lingji.app.domain.provider.ProviderConfig
import com.lingji.app.domain.provider.ProviderModel

object NewProviderConfig : ProviderConfig {
    override val id = "NEWPROVIDER" // 与 APIProvider 枚举名一致
    override val displayNameRes = R.string.provider_newprovider
    override val defaultBaseUrl = "https://api.newprovider.com/v1"
    override val defaultModelId = "new-model"
    override val models = listOf(
        ProviderModel(id = "new-model", name = "New Model", description = "...")
    )
    override val supportsThinking = false
    override val supportsThinkingField = false
    override val authHeaderName = "Authorization"
    override val authHeaderPrefix = "Bearer "
}
```

#### 2. 添加请求策略

如果接口兼容 OpenAI `/chat/completions`，可直接复用 `OpenAICompatibleStrategy`；否则新建 `app/src/main/java/com/lingji/app/data/remote/strategy/NewProviderStrategy.kt`。

#### 3. 添加设置页 UI

新建 `app/src/main/java/com/lingji/app/ui/settings/newprovider/NewProviderSettingsUI.kt`，按需暴露：

```kotlin
@Composable
fun NewProviderEndpointSettings(...) { ... }

@Composable
fun NewProviderModelSettings(...) { ... }
```

如果该供应商没有 endpoint 预设，可只实现 `NewProviderModelSettings`。

#### 4. 注册到分发器

在以下两个注册表中各加一行：

- `ProviderRegistry.kt`：`APIProvider.NEWPROVIDER to NewProviderConfig`
- `RequestStrategyRegistry.kt`：`APIProvider.NEWPROVIDER -> NewProviderStrategy()`

在以下两个分发器中各加一个分支：

- `ProviderEndpointSettings.kt`
- `ProviderModelSettings.kt`

#### 5. 添加字符串资源

在 `app/src/main/res/values/strings.xml` 中按供应商分组添加：

```xml
<!-- 设置：NewProvider -->
<string name="provider_newprovider">New Provider</string>
<string name="newprovider_url_preset">URL 预设</string>
<string name="newprovider_custom_url">自定义 URL</string>
```

#### 6. 在 `APIProvider` 枚举中添加值

编辑 `app/src/main/java/com/lingji/app/domain/model/Models.kt`：

```kotlin
enum class APIProvider { OPENAI, DOUBAO, XIAOMI, NEWPROVIDER }
```

### 禁止事项

- 禁止在 `SettingsScreen.kt` 中新增供应商专属 `if/when` UI 逻辑。
- 禁止在 `LLMService.kt` 中新增 `when(settings.provider)` 分支处理 header 或请求体。
- 禁止在 `Models.kt` 中堆放供应商预设数据类或 object。

### 修改现有供应商

只修改该供应商自己的文件：

- 改模型列表 / 默认 URL → 改 `domain/provider/<provider>/<Provider>Config.kt`
- 改认证方式 / 请求体字段 → 改 `data/remote/strategy/<Provider>Strategy.kt`
- 改设置页交互 → 改 `ui/settings/<provider>/<Provider>SettingsUI.kt`

### 验证命令

每次修改后必须执行：

```bash
./gradlew :app:compileDebugKotlin
```

### 模拟器同步

每次完成修改后，**必须**将最新 APK 同步到模拟器：

```bash
./gradlew :app:installDebug
```

- 若当前有可用模拟器/设备，则执行同步。
- 若没有任何可用模拟器/设备，可跳过同步，但需记录原因。
- 同步失败时，优先修复导致失败的问题；非本修改引起的环境问题，可在说明后跳过。

## 发布规范

### 版本号管理

- 版本号格式：`major.minor.patch`（如 `1.3.0`）
- `versionName` 和 `versionCode` 在 `app/build.gradle.kts` 中定义
- `versionCode` 每次发布递增（整数）
- **递增哪一位由本次更新内容决定**：
  - 本次有**新功能添加**：递增第二位版本号（minor），例如 `3.2.0 → 3.3.0`。
  - 本次**只有问题修复或体验优化**：递增第三位版本号（patch），例如 `3.3.0 → 3.3.1`。
  - 第一位主版本号（major）在没有用户明确指令前**不得变更**。
- **版本号由 agent 根据本次更新内容自行判断和维护**，用户不需要指定或记忆版本号。

### 发布流程

1. **代码提交**：所有变更必须先提交到 `main` 分支
2. **版本号更新**：版本号按上文「版本号管理」的规则确定（新功能进 minor，仅修复/优化进 patch，major 不动；由 agent 判断，不需要用户指定），再在 `app/build.gradle.kts` 中更新 `versionName` 和 `versionCode`
3. **写入本版更新日志（必须，由 agent 完成）**：应用内「设置 → 应用 → 历代更新日志」显示的是随包内置的数据，发版前必须把本版内容写进去，否则用户装上新版却看不到本版的更新说明。
   - 通读 `git log v{上一版}..HEAD` 以及本版尚未提交的改动，把**用户可感知**的变化写进 `docs/changelog/current.md`：
     - 顶部一级标题 `# {versionName}`（版本号必须与 `build.gradle.kts` 一致）
     - 用 `## 新功能` / `## 优化` / `## 修复` 分组，一条一行；面向用户描述，不写类名 / 方法名
     - 涉及数据库迁移的单独写在 `## 数据库升级`
   - 生成内置数据并核对输出：
     ```bash
     python ../tools/gen_changelog.py
     ```
     脚本以 `current.md` 覆盖本版条目、从 GitHub Release 补齐历史版本；若提示版本号不一致，先对齐 `versionName` 再重跑。
   - `app/src/main/res/raw/changelog.json` 必须与代码一起提交（随第 6 步的提交带上），否则安装包里没有本版日志。
   - **这一步由 agent 主动完成，不需要用户提醒**。两道硬拦截兜底，漏写无法产出安装包：
     - `../tools/gen_changelog.py` 在 `current.md` 标题与 `versionName` 不一致、或文件缺失时直接 `exit 1`；
     - release 构建的 `preReleaseBuild` 会校验 `changelog.json` 顶部版本，对不上就 `BUILD FAILED` 并打印修复步骤。
     - 只有确实不需要日志的自测包才用 `-PskipChangelogCheck=true` 跳过，不要用它绕过发布。
4. **构建正式包**：
   ```bash
   ./gradlew :app:assembleRelease
   ```
5. **安装包命名**：输出文件名格式为 `LingBook_v{versionName}.apk`
   - 例如：`LingBook_v1.3.0.apk`
   - 构建产物位于 `app/build/outputs/apk/release/`
6. **提交并打标签**：
   ```bash
   git commit -am "chore(release): bump version to {versionName} (versionCode {versionCode})"
   git tag v{versionName}
   git push && git push --tags
   git push gitee main && git push gitee v{versionName}
   ```
7. **创建 GitHub Release**：
   - 主仓库为 `CaAlO22/LingBook`。为兼容 v3.6.2 及更早版本内置的 GitHub 更新地址，下一版公开发布时，请在 `CaAlO22/LingBook-Android` 同步发布相同标签、说明和 APK，并验证两边的 `/releases/latest`。
   - 标题格式：`灵记LingBook_{versionName}`
   - 安装包文件名：`LingBook_v{versionName}.apk`
   - Release Notes 详细列出所有更新内容，内容以 `docs/changelog/current.md` 为准，与内置更新日志保持一致
   - **网络注意**：GitHub 的 HTTPS 传输通道（`github.com:443`）在国内网络/代理环境下可能被阻断，表现包括 `CONNECT tunnel failed, response 502`、`Recv failure: Connection was reset`、`Failed to connect to github.com:443`、`Empty reply from server`、`OpenSSL SSL_read: ... unexpected eof while reading`，也可能是命令长时间无任何输出直到超时被 SIGTERM 打断（v1.6.9 发布时即为后者）。而 `api.github.com` 通常仍可访问。
     - 现象：`git push origin main` 反复失败，但 `gh release list` / `gh api` 正常。
     - 判断：`git ls-remote origin HEAD` 失败 + 直接访问 `https://api.github.com` 返回 200，即为此情况。
     - **首选绕行：改用 SSH 通道推送**（v1.7.0 发布时验证有效——当时 HTTPS 被 reset，而 SSH 完全正常）：
       ```bash
       # 1. 先验证连通性与认证（:22 常被单独放行）
       timeout 12 bash -c "exec 3<>/dev/tcp/github.com/22" && echo OK
       ssh -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 -T git@github.com   # 期望 "Hi <user>! You've successfully authenticated"
       # 2. 用 SSH 地址推送（无需修改 origin）
       git push git@github.com:CaAlO22/LingBook.git main
       git push git@github.com:CaAlO22/LingBook.git v{versionName}
       # 3. 之后照常使用 gh release create（走 api.github.com）
       ```
       排查代理干扰可用 `env -u HTTP_PROXY -u HTTPS_PROXY git ls-remote origin HEAD`。
     - **若 SSH 也不通**：不要改用 `gh release create --target` 绕过——本地提交尚未推送到 GitHub，以远端 main 为 target 会打出指向错误 commit 的标签。此时应如实告知用户 GitHub 侧未同步（含落后的 commit 数量），待网络恢复后补执行 `git push` 与 `gh release create`。Gitee 侧不受影响，应照常完成。
     - 标签需单独推：`git push main` 不会带上标签；历史版本若曾漏推，可一次性补推（如 `git push git@github.com:CaAlO22/LingBook.git v1.6.8 v1.6.9`）。
8. **创建 Gitee Release**：
   - Gitee 的 `/releases/latest` API 存在 bug（返回最旧而非最新 Release），app 已通过遍历 Release 列表按版本号取最大值绕过，但仍需在 Gitee 创建 Release 以上传 APK 供用户直接下载。
   - **编码注意（重要）**：PowerShell 默认编码为 GB2312 (CP936)，直接用 `curl.exe -d $body` 传参会将中文转码为 GB2312，Gitee 按 UTF-8 解析后变为乱码（`???`）。**必须用 `--data-binary "@file.json"`** 让 curl.exe 直接读取文件原始字节，绕过 PowerShell 编码转换。读取 token 时也必须用 `[System.IO.File]::ReadAllText(..., [System.Text.Encoding]::UTF8)` 而非 `Get-Content`。
   - **推荐替代（v1.7.0 起验证）**：直接用 Python（`urllib` + `json.dumps(..., ensure_ascii=False).encode("utf-8")`）调用 Gitee API，从源头规避 PowerShell 编码问题，且 multipart 上传 APK 无需拼接 shell 转义。构建 opener 时必须绕过环境代理：`urllib.request.build_opener(urllib.request.ProxyHandler({}))`，否则本地代理会返回 502 或破坏大文件上传。参考脚本 `tmp/gitee_release_170.py`。
   - **响应读取同理（重要）**：`curl.exe` 的 stdout 直接被 PowerShell 捕获时同样会被按 GBK 解码，中文变乱码，导致 `ConvertFrom-Json` 解析失败或拿到错数据。**一律用 `curl.exe -o "tmp/xxx.json"` 把响应直接落盘**，再用工具读取该文件；不要 `$resp = curl.exe ...` 后赋值解析。
   - **幂等注意**：Gitee 创建 Release 会因网络重试而重复提交，第二次会返回「该标签已经存在发行版」。遇到该报错说明**第一次实际已成功**，应改为查询 `GET /releases` 列表取回 `id`，不要重复创建。
   - 步骤：
     1. 准备 release body JSON 文件（UTF-8 编码，不含 token）：
        ```json
        {"tag_name":"v{versionName}","name":"灵记LingBook_{versionName}","body":"<release notes，与 GitHub 一致>","target_commitish":"main"}
        ```
     2. 创建 Release（token 从 `release_body.json` 读取，该文件已 gitignore）：
        ```powershell
        $json = [System.IO.File]::ReadAllText("$PWD\release_body.json", [System.Text.Encoding]::UTF8)
        $token = ($json | ConvertFrom-Json).access_token
        curl.exe -s -X POST "https://gitee.com/api/v5/repos/caalo22/ling-book-android/releases?access_token=$token" -H "Content-Type: application/json" --data-binary "@<body文件路径>"
        ```
     3. 从返回 JSON 中获取 `id`（Release ID），重命名并上传 APK：
        ```powershell
        Copy-Item "app\build\outputs\apk\release\app-release.apk" "app\build\outputs\apk\release\LingBook_v{versionName}.apk"
        curl.exe -s -X POST "https://gitee.com/api/v5/repos/caalo22/ling-book-android/releases/{release_id}/attach_files?access_token=$token" -F "file=@app\build\outputs\apk\release\LingBook_v{versionName}.apk"
        ```

### Release Notes 规范

- 按功能类型分组：新功能、优化、修复
- 每条更新简洁描述改动内容
- 使用中文撰写
- **不要只把当前任务的更改写进去**：在撰写前必须先比对上一发布版本（`git log v<上一版>..HEAD`、`git diff v<上一版>..HEAD --stat` 等）并通读所有相关 commit 与改动，确保把上次发布以来的全部用户可感知变更都纳入更新日志，避免遗漏。

## 云同步验证规范

改动云同步相关代码后，除编译外应做一次模拟器端到端验证。以下流程已在 v1.7.0 验证有效。

### 1. 启动服务端

```bash
cd ../server && python lingji_sync_server.py --port 8765 --db test_emu.db --token testtoken
```

服务端进程必须**以受管后台任务常驻**；用普通 `nohup ... &` 启动会被回收，导致后续所有连接失败，并误判为网络故障。

### 2. 打通模拟器 → 宿主

局域网直连（`10.0.2.2`）常被宿主防火墙拦截，**优先用 adb 端口反转发**，应用内服务器地址填 `127.0.0.1`：

```bash
adb reverse tcp:8765 tcp:8765
```

### 3. 注入同步配置（免 UI 操作）

先 force-stop，再写入 SharedPreferences，随后启动应用即触发自动同步：

```bash
adb shell am force-stop com.lingji.app
adb push "D:/.../tmp/sync_prefs.xml" /data/local/tmp/sync_prefs.xml
adb shell "run-as com.lingji.app cp /data/local/tmp/sync_prefs.xml shared_prefs/sync_prefs.xml"
adb shell am start -n com.lingji.app/.MainActivity
```

`sync_prefs.xml` 键：`enabled` / `host` / `port` / `token`。同步后回读该文件可确认 `device_id`、`last_rev`、`watermark`、`last_sync_msg`（形如「同步成功（上传 N，下载 N，删除 N）」）。验证完成后删除该文件恢复默认未启用状态。

### 4. 核对结果

- **App 端**：`run-as` 导出数据库时**必须连 `-wal` 一起导出**。Room 默认 WAL 模式，只取主库会读到旧快照，表现为「远端变更没生效」的假故障：
  ```bash
  adb shell "run-as com.lingji.app cat databases/lingji_database > /data/local/tmp/db"
  adb shell "run-as com.lingji.app cat databases/lingji_database-wal > /data/local/tmp/db-wal"
  # 两者拉到同一目录并保持命名，再用 sqlite3 打开主库即自动合并 WAL
  ```
- **服务端**：直接查 `entities` / `tombstones` / `meta.rev` 三张表。
- **推荐用例**：全量上传 → 增量拉取 → 远端改名与新增 → 远端墓碑删除 → 恢复原值 → **连续两轮同步确认 `rev` 不增长**（验证防回声水位线）。

### 5. 环境注意

- Bash 工具下 adb 命令需前置 `adb start-server; adb wait-for-device`（守护进程可能被回收，设备会短暂 offline）。
- Git Bash 会把 `/data/local/tmp/...` 误转成 Windows 路径：拉取时用 `MSYS_NO_PATHCONV=1 adb pull /data/local/tmp/x ./x`，且本地路径写成 `D:/...` 形式。
- 宿主环境自带 `HTTP_PROXY`，curl/urllib 直连 localhost 可能返回 502 或连接被拒；Python 侧用 `urllib.request.build_opener(urllib.request.ProxyHandler({}))`，或改用原始 socket 验证。

## 项目通用约定

- 语言：Kotlin + Jetpack Compose。
- 依赖注入：Hilt。
- 数据库：Room。
- 网络：OkHttp + Retrofit（LLM 调用直接使用 OkHttp）。
- 字符串资源统一放在 `app/src/main/res/values/strings.xml`，按功能分组注释。
- 位图释放：Compose 绘制路径里**不要**自己写 `bitmap.recycle()`。本地解码的图用
  `rememberOwnedBitmapState` / `rememberDecodedBitmap`（见 `ui/components/BitmapRelease.kt`），
  进入共享缓存（HTML 快照 LruCache、coil）的图调 `BitmapRelease.adoptShared` 登记后交给缓存管。
  原因：`DisposableEffect.onDispose` 在 applyChanges 阶段执行，同帧回收会打掉正要绘制或还压在
  RenderThread 里的位图，表现为 `Canvas: trying to use a recycled bitmap` 直接闪退。
  数据层（截图、导入、压缩）里本地创建本地用完的 `recycle()` 不在此列。

## 下载与安装规范

- 执行任何下载或安装操作（包括但不限于 SDK 组件、系统镜像、命令行工具、依赖包、第三方二进制文件等）**必须先向用户二次确认**，说明将要下载/安装的内容、来源及预计大小，获得明确同意后方可执行。
