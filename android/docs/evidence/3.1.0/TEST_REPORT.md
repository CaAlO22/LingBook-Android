# 3.1.0 测试收口清单（2026-12-04）

> 发布已冻结：未打 tag、未建 Release、未推送、未构建/签名 release、未改 versionName/versionCode（仍 3.0.0/62）与更新日志。

## A. 已测通过

| # | 项 | 结果与证据 |
|---|---|---|
| 1 | Room 36→37 迁移（base64 图标→lingji://img） | 真机迁移成功，资产文件 SHA-256 与内嵌 PNG 一致（a10c42e3…），笔记未受影响；重复执行迁移无重复资产（幂等）；再次编辑保存图片引用与文件均保留。截图 01_home_after_migration / 05_workflow_edit / 09_save / 13 / 14 |
| 2 | 三个同步开关 | 工作流开关关闭时服务器无任何工作流/节点/资产，笔记与对话正常上传；开启后上传 1 工作流 + 2 节点 + 1 资产，哈希一致；默认跟随笔记（截图 37/38） |
| 3 | 大图分块上传 | 27,011,273 B PNG 分 7 块上传，服务器文件哈希与本地一致，元数据 storage=chunked；篡改分块返回 422，服务器未落盘（server.log / server2.log） |
| 4 | 双数据目录同步往返 | 模拟设备 B（新 device_id、清空本地）拉取 91 条，笔记/对话/工作流/节点全部恢复，两张资产（99 B、27 MB）哈希一致（20/22_deviceB_*） |
| 5 | 单工作流 zip 导出 | 包内 manifest.json + nodes/00.md、01.md + assets 两图（99 B、27,011,273 B），结构完整（tmp/e2e/exported.zip） |
| 6 | 缺图 zip 导入 | 删除 big1.png 后导入成功，生成「E2E迁移验证 (2)」，只复制存在的 1 个资产；打开节点预览显示替代文本「大图」，不崩溃（27–31 截图） |
| 7 | 删除工作流清理资产 | 本地 files/workflows/e2e_wf_migrate 目录删除；同步后服务器产生 tombstones（工作流、2 节点、2 资产，rev 98–102），服务器资产目录同步删除（39 截图 + e2e2.db） |
| 8 | 自动化测试 | Android 单测 372 个：0 失败 0 错误 1 跳过（tmp/e2e/unit_tests_final.log）；服务端 test_workflow_sync.py 11/11 OK（tmp/e2e/server_tests_final.log） |

## B. 未测（需人工/真实环境）

- click / pre_click 真机行为（红点截图、无障碍点击）——仅 shared/core JVM 单测。
- 中断后转普通对话、resume_workflow 恢复——需配置 LLM，仅单测覆盖。
- 导入后实际「运行」工作流全流程——需 LLM/API Key。
- 两台物理设备经真实局域网同步——本次用两个应用数据目录 + 本机服务器模拟。
- 大图在界面中的实际像素渲染——仅验证哈希、文件与降级文本。
- 3.0.0 正式包覆盖升级到 3.1.0——发布冻结，无 release 包。

## C. 未通过

- 无。

## 备注

- 测试数据仅在 MuMu 模拟器；设备 A 备份：android/tmp/appdata_before.tgz、android/tmp/e2e/deviceA.tgz。
- 本轮未提交任何 commit，HEAD 仍为 92dfd7f；工作区改动（含 desktop）原样保留，未推送。
