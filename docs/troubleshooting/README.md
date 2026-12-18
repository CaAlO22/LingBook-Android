# 故障排查

[文档索引](../README.md) · [开发与测试](../development/README.md) · [发布清单](../release/README.md)

## 构建和启动

| 现象 | 优先检查 |
| --- | --- |
| 根目录找不到 Gradle 或缺少共享源码 | 使用完整仓库，从 `android/` 或 `desktop/` 执行各自的 Wrapper。PowerShell 用 `.\gradlew.bat`，POSIX shell 用 `sh gradlew` |
| Android 找不到 SDK | 检查 Platform 36 和 JDK 17。`android/local.properties` 中只调整 `sdk.dir`，保留原签名配置 |
| 发布包提示日志版本不匹配 | 对照 `versionName`、[日志源](../../android/docs/changelog/current.md)一级标题和生成 JSON 首条，在根目录重新执行 `python tools/gen_changelog.py` |
| Windows 程序双击无响应或预览缺少模块 | 保留完整的 `app/Lingji/` 目录，检查 JDK 21 与 `jdk.unsupported.desktop`。用 `--data` 指向空目录区分数据问题与启动问题 |
| 模拟器离线或 adb 路径错误 | 依次执行 `adb start-server`、`adb devices`，选定设备后再执行 `adb wait-for-device`。Git Bash 可能重写设备绝对路径，必要时在该条命令前加 `MSYS_NO_PATHCONV=1` |

## 同步和数据

先按[本机检查步骤](../../server/README.md#本机试运行)请求 `/api/ping`。不要把重置、清表或「覆盖云端」作为连接测试。

| 现象 | 检查和恢复 |
| --- | --- |
| 手机连不上电脑 | 手机的 `127.0.0.1` 指向手机本身。USB 调试时执行 `adb reverse tcp:8765 tcp:8765`。局域网环境检查服务监听地址、防火墙和实际端口 |
| 端口占用或连接到了空库 | 桌面内嵌服务与 Python 都默认使用 8765。确认哪个进程监听该端口。可用 `Lingji.exe --sync-port 8766` 或 Python 的 `--port` 改端口，同时调整客户端 |
| 本机请求出现 502 | 检查代理是否接管 localhost。可用 `curl.exe --noproxy 127.0.0.1` 直连本机服务。自动化脚本可用 `urllib.request.ProxyHandler({})` |
| API 返回 401 | 核对服务端 `--token` 和客户端令牌，区分同步鉴权、模型密钥和更新源令牌。能打开 `/admin` 不代表数据接口已授权 |
| 协议不兼容或返回 409 | 查看 `schemaVersion`，先备份并升级服务端到 v7，再更新各端。不要手动篡改版本号 |
| 主动任务不执行或返回 412 | 检查「灵记想说」、模型、内容同步开关和当前执行者。重新同步领取进度，避免重放旧提交。详见[交接和故障恢复](../architecture/agent-coordination.md#交接和故障恢复) |
| 同步成功但内容缺失 | 先区分首页未收录碎片与笔记内碎片，核对双方类别和水位线。检查 Room 主库时同时保留 WAL，工作流图片还要核对资产目录。见[同步验证](../development/sync.md) |

## 发布和更新

- **GitHub 能查 Release，却无法推送。** 比较 `git ls-remote origin HEAD` 和 `gh api repos/CaAlO22/LingBook` 的结果。Git 和 API 可能走不同通道。若 HTTPS 超时，先用 `ssh -T git@github.com` 核实已配置的账号，确认可用后可直接向 `git@github.com:CaAlO22/LingBook.git` 推送指定分支与本次标签。SSH 也失败时记录未同步的提交，恢复后补推。其他可用渠道按发布流程独立核验。
- **发布标签缺失。** 检查 `git ls-remote --tags origin` 和本地目标提交。只补缺失标签。不要用 `gh release create --target main` 在落后的远端分支创建替代标签。
- **客户端无法发现新版。** 先确定设置中选择的更新源。GitHub 匿名 API 限流时核对网页 `/releases/latest` 的跳转。旧安装包还会查询 [LingBook-Android](https://github.com/CaAlO22/LingBook-Android/releases/latest)，检查[兼容发布步骤](../release/README.md#6-发布与核验)。Gitee 对照版本列表检查目标版本。
- **Gitee 中文乱码或重复发布。** 通过 API 发送中文时，用 UTF-8 JSON 文件和 `curl.exe --data-binary "@body.json"`，响应以 `-o response.json` 落盘并按 UTF-8 读取。重试前按标签查已有 Release 与附件。遇到标签已存在，先找回原发布 ID，再补缺失附件。令牌不得写进示例文件或日志。
