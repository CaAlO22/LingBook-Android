# 发布灵记

[文档索引](../README.md) · [构建检查](../development/README.md) · [发布故障排查](../troubleshooting/README.md#发布和更新)

主仓库为 [CaAlO22/LingBook](https://github.com/CaAlO22/LingBook)。同步协议 v7、Android 应用版本、Room 数据库版本和桌面安装包版本分别维护。发布说明中请提醒使用者先备份并升级服务端，再更新客户端，并注明[混用旧客户端时的注意事项](../architecture/agent-coordination.md#使用和升级)。

## Android 发版清单

### 1. 确定范围

在仓库根目录确认 `main`、工作区、上次发布标签与此次将要交付的改动。对照上次发布以来的完整提交和未提交修改，记录所有用户可感知的变化。只将本次发布需要的修改提交到 `main`。不要把个人数据、凭据或临时产物带入提交。

```powershell
git status --short --branch
git remote -v
$previous = Read-Host '输入上次发布的标签，含 v'
git log --oneline "$previous..HEAD"
git diff --stat "$previous..HEAD"
```

### 2. 更新版本

由负责发布的 agent 根据变更更新 [android/app/build.gradle.kts](../../android/app/build.gradle.kts) 中的 `versionName` 和 `versionCode`。新增功能递增次版本并将补丁位归零，仅修复或优化时递增补丁位。每次发版递增整数 `versionCode`。未经用户明确指示不修改主版本号。

### 3. 生成内置更新日志

1. 更新 [current.md](../../android/docs/changelog/current.md)。一级标题为 `# X.Y.Z`，不含 `v`，与 `versionName` 一致。写明日期，用中文按「新功能」「优化」「修复」分组，一条一行，数据库迁移单列「数据库升级」。说明实际变化，避免类名和方法名。
2. 在仓库根目录执行 `python tools/gen_changelog.py`。脚本读取当前条目、拉取历史 Release，保留既有版本的原始日期和顺序。离线时沿用已有记录。
3. 检查 [changelog.json](../../android/app/src/main/res/raw/changelog.json) 首条版本、日期、中文内容和历史顺序，连同日志源一起提交。日志源缺失或版本不符时生成失败，`preReleaseBuild` 还会核对 JSON 顶部版本。`-PskipChangelogCheck=true` 仅供无需日志的自测包使用。

### 4. 签名、构建与验收

按[验证清单](../development/README.md)完成回归。确认 `android/local.properties` 中的 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 指向原发布密钥。保持签名连续，避免用户无法覆盖安装。禁止提交密钥文件或在输出中展示密码。

```powershell
# 仓库根目录，执行完成后回到根目录
Push-Location android
try { .\gradlew.bat :app:assembleRelease } finally { Pop-Location }
if ($LASTEXITCODE -ne 0) { throw '正式包构建失败' }
$version = Read-Host '输入此次 versionName，不含 v'
$tag = "v$version"
$apk = "android/app/build/outputs/apk/release/LingBook_$tag.apk"
Copy-Item -LiteralPath 'android/app/build/outputs/apk/release/app-release.apk' -Destination $apk
Get-FileHash -Algorithm SHA256 -LiteralPath $apk
```

核对 APK 签名、版本、覆盖安装和应用内历代更新日志。记录文件名、字节大小和 SHA-256，各渠道使用同一个文件。

### 5. 提交与标签

确认本版代码、资源、迁移、日志源和生成文件都已纳入提交。核对暂存内容，提交版本变更。在确认发布后创建 `vX.Y.Z` 标签，推送指定分支和本次标签。以下命令沿用上一步的 PowerShell 变量。

```powershell
git diff --cached --stat
git status --short
# 版本提交完成后
git tag $tag
git push origin main "refs/tags/$tag"
git push gitee main "refs/tags/$tag"
git rev-parse HEAD
git ls-remote origin refs/heads/main "refs/tags/$tag"
git ls-remote gitee refs/heads/main "refs/tags/$tag"
```

每个目标都要核对提交和标签。未配置 `gitee` 时先核实远程地址 `git@gitee.com:caalo22/ling-book-android.git`。网络中断时检查实际状态，避免用远端旧提交创建标签。不要推送无关的本地标签。

### 6. 发布与核验

| 渠道 | 交付要求 |
| --- | --- |
| [GitHub 主仓库](https://github.com/CaAlO22/LingBook/releases) | 标题 `灵记LingBook_X.Y.Z`，标签 `vX.Y.Z`，附件 `LingBook_vX.Y.Z.apk`。发布说明与内置日志对应，去掉维护者注释 |
| [旧版 GitHub 更新源](https://github.com/CaAlO22/LingBook-Android/releases) | v3.6.2 及更早版本仍查询此地址。迁移后的首次公开更新要把同一标签推到旧仓库，核对标签指向，再同步发布相同说明与 APK，使老用户能升级 |
| [Gitee](https://gitee.com/caalo22/ling-book-android/releases) | 使用同一标签、标题、中文说明和 APK。检查 Release 列表中的版本号与附件，避免依赖单个 latest 返回值 |

GitHub 可用 `gh release create` 配合 `--repo`、`--verify-tag` 和 `--notes-file`。旧更新源可单独推送指定标签，无需更改 `origin` 或覆盖旧仓库的主分支。Gitee 可在发布页上传，若通过 API 上传，先创建 Release，按返回的发布 ID 上传附件。

发布后确认两个 GitHub 地址的 `/releases/latest` 指向目标版本。分别下载各渠道附件比对摘要，核对客户端版本识别、下载和安装流程。记录尚未成功的渠道和落后的提交，补发时复用已验证产物。

## Windows 桌面端

桌面端按 [desktopApp 构建配置](../../desktop/desktopApp/build.gradle.kts) 管理 `packageVersion`。依照[桌面指南](../../desktop/README.md#启动)生成程序目录和 MSI。用独立数据目录做启动、保存、重启、输入法、预览及同步回归。保留随包运行时，分发时说明数据目录、版本和服务端要求。桌面构建不单独替换 Android 更新源的最新版本。
