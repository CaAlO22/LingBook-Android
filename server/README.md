# 灵记同步服务 · 协议 v7

[项目首页](../README.md) · [Android 同步类别](../android/README.md#云同步与备份) · [桌面端](../desktop/README.md#和手机同步) · [任务交接](../docs/architecture/agent-coordination.md)

跨设备长期使用时，可以在一台常开的电脑上运行 [Python 服务](lingji_sync_server.py)。它只依赖 Python 3.8+ 标准库，数据保存在 SQLite 和附件目录中。桌面端也有[内嵌服务](../desktop/syncServer/src/main/kotlin/com/lingji/syncserver/EmbeddedSyncServer.kt)，默认只监听本机，可在桌面同步页改为监听局域网并设置令牌。两者默认使用同一端口，同机运行时请给其中一个另选端口，使用独立数据目录。

## 本机试运行

先在仓库根目录执行以下命令。示例只监听本机，使用仓库忽略的临时目录和测试令牌。若已有同名测试库，请换一个新目录。

```sh
mkdir tmp
python server/lingji_sync_server.py --host 127.0.0.1 --port 8765 --db tmp/test.db --assets tmp/test_assets --token local-test-only
```

如果 `tmp/` 已存在，跳过第一行。保持终端运行。另开终端，在 PowerShell 中检查连接。

```powershell
Invoke-RestMethod -Uri http://127.0.0.1:8765/api/ping -Headers @{Authorization = 'Bearer local-test-only'}
```

返回的 `ok` 应为 `true`，`schemaVersion` 应为 `7`。测试结束用 Ctrl + C 停止服务。

## 连接设备

- **Android 模拟器或 USB 调试手机。** 在运行服务的电脑执行 `adb reverse tcp:8765 tcp:8765`。手机打开「设置 → 云同步」，填写地址 `127.0.0.1`、端口 `8765` 和测试令牌。先只选测试类别，点「测试连接」和「立即同步」。断开后可用 `adb reverse --remove tcp:8765` 移除映射。
- **局域网。** 将 `--host` 换成服务器在可信网络中的实际地址，使用独立的私密令牌和仓库外的数据目录。客户端填写同一地址、端口和令牌。限制可访问该端口的设备，避免把服务直接暴露到公网。
- **桌面端。** 在同步页填入同一服务的参数并选择类别。更换服务前先备份，确认所连的数据库和其他设备一致。

**服务默认监听所有网卡且不要求令牌。** 请显式指定 `--host` 和 `--token`。客户端使用 HTTP，令牌用于鉴权，传输内容没有因此加密。同步模型配置或更新源令牌前请先确认网络和服务可信。持有服务令牌的设备可以访问同一同步库及管理接口。

## 运行参数

| 参数 | 默认值 | 用途 |
| --- | --- | --- |
| `--host` / `--port` | `0.0.0.0` / `8765` | 监听地址及端口 |
| `--db` | `lingji_sync.db` | 相对路径从启动命令所在目录计算 |
| `--assets` | 数据库旁的 `lingji_sync_assets/` | 存放工作流图片等二进制资产 |
| `--token` | 无 | 启用后，API 请求需携带 `Authorization: Bearer <令牌>` |

管理页位于 `/admin`。页面本身可以打开，数据接口使用同一套鉴权。清表和删除会影响同步结果，操作前先备份。运行 `python server/lingji_sync_server.py --help` 查看完整参数。

## 备份与恢复

1. 先暂停各端同步，停止服务，记录启动参数中的数据库与附件路径。
2. 同时复制数据库、仍存在的同名 `-wal` 文件和整个附件目录。为备份标记时间，保留上一个可用副本。仅复制数据库可能丢失工作流图片。
3. 在单独目录恢复同一批次的文件，保留数据库与 WAL 的命名关系。用另一端口启动服务，检查 `/api/ping`、管理页条目及实际附件。
4. 验证通过后再切换客户端。旧设备上线可能重新合并修改和删除记录，先用一台测试设备核对。

**升级到 v7** 时先备份并更新服务端，再升级所有连接这份库的客户端。旧客户端参与同步期间，先关闭其「灵记想说」。执行设备、租约和交接失败的处理见[主动任务交接](../docs/architecture/agent-coordination.md)。

## 维护模型目录

目录提供可选模型列表。手机可在「云同步 → 模型列表」刷新，无需开启个人模型配置同步。以下命令从仓库根目录执行，示例操作上面的测试库。维护实际服务时，使用与启动服务相同的数据库和附件路径。

```sh
python server/lingji_sync_server.py --db tmp/test.db --assets tmp/test_assets --dump-catalog tmp/catalog.json
# 编辑 tmp/catalog.json，核对供应商和模型标识后再导入
python server/lingji_sync_server.py --db tmp/test.db --assets tmp/test_assets --import-catalog tmp/catalog.json
```

省略 `thinkingLevels` 会沿用供应商默认档位，空数组表示该模型不支持思考。成功导入后目录版本递增。请勿在目录中填写个人密钥。

[同步回归与协议检查](../docs/development/sync.md) · [连接和数据问题](../docs/troubleshooting/README.md)
