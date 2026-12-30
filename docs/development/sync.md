# 同步验证 · v7

[开发指南](README.md) · [部署服务](../../server/README.md) · [执行权与交接](../architecture/agent-coordination.md)

## 自动测试

从仓库根目录运行。Python 测试使用临时数据，无需连接手机。协议脚本会启动独立的本机测试服务。

```sh
python -m unittest server.test_agent_lease server.test_workflow_sync
python tools/verify_sync_protocol.py
```

前者覆盖租约竞争、续租、转移、重复提交和工作流同步。后者检查 `/api/ping` 的版本、旧客户端兼容性、版本拒绝和模型目录导入导出。还需运行[Android 单测和桌面完整构建](README.md)，检查 `SyncProtocolTest`、`SyncCategoryGatingTest`、`DesktopSyncIntegrationTest` 与 `SyncServerContractTest`。

## 模拟器联调

1. 按[本机试运行](../../server/README.md#本机试运行)启动独立测试库。保持终端或受管后台任务存活。检查 `/api/ping`，确认 `schemaVersion = 7`。同机已有内嵌服务时避开其端口。
2. 在可用的 Debug 测试设备上按[连接设备](../../server/README.md#连接设备)配置反向端口和令牌。使用虚构数据。核对笔记、工作流、对话、模型和更新源令牌五个开关，尤其留意工作流和对话默认跟随笔记的行为。
3. 做一次全量上传。第二端增量拉取，随后测试远端改名、新增、删除和恢复原值。让两端再同步两轮，没有新写入时普通内容的 `rev` 应保持不变。
4. 分别测试开启和关闭类别。核对笔记内碎片可以同步、首页未收录碎片只保存在本机。验证工作流的正文与图片都能读取。模型和更新源令牌只用虚构凭据。
5. 用两台 Android 测试设备验证执行权。第一台开始任务后手动转移到第二台，旧持有者提交应被拒绝。确认不会重复记账或重复投递。再停掉同步服务或断网，确认持有者或其他设备仍会回退到本地整理；恢复服务后合并进度和候选，不重复当天日记。桌面端同步时显示执行者与租约状态，普通手动任务不受租约限制。
6. 验证后恢复原配置，移除本次端口映射，关闭测试服务。不要在个人库上试验重置或覆盖云端。

## 定位同步差异

| 在哪里查 | 需要核对的内容 |
| --- | --- |
| Android 配置 | [SyncConfigStore](../../android/app/src/main/java/com/lingji/app/data/sync/SyncConfigStore.kt) 的 `device_id`、`last_rev`、`last_sync_msg` 和各类别 `watermark_*` |
| 本机数据 | Room 的 `lingji_database` 和仍存在的同名 `-wal`。单独查看主文件可能读到旧快照 |
| 服务端 | `entities`、`tombstones`、`meta` 和图片资产目录。主动任务另查 `agent_control`，核对持有者、代次、序号和进度 |

自动化如需预置配置，仅在独立 Debug 模拟器上操作。先备份原配置并停止应用，使用虚构的 `sync_prefs.xml`。按源码设置字符串 `host`、`token`、整数 `port` 和五个布尔值 `sync_notes`、`sync_workflows`、`sync_chat`、`sync_models`、`sync_tokens`。可用 `adb push` 放到设备临时目录，再用 `run-as com.lingji.app` 写入 `shared_prefs/sync_prefs.xml`。测试结束恢复并清理临时副本。

提取 Room 快照时先停止写入，在同一目录中保留主库和仍存在的 WAL 文件，名称分别为 `lingji_database` 和 `lingji_database-wal`。需要核对笔记类型时，使用 [check_subject_type_consistency.py](../../tools/check_subject_type_consistency.py) 对独立副本做只读检查。

[找不到设备、请求返回 401 或版本不兼容](../troubleshooting/README.md#同步和数据)
