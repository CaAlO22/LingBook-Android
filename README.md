<div align="center">

<img src="android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="88" alt="">

# 灵记 LingBook

**随手记下碎片，整理成有出处的笔记。**

[**下载 Android 版**](https://github.com/CaAlO22/LingBook/releases/latest)　·　[手机使用指南](android/README.md)　·　[Windows 桌面端](desktop/README.md)　·　[自建同步服务](server/README.md)

</div>

灵记是一款本地优先的笔记应用。你可以离线写笔记、插入图片、管理待办。接入自己的模型后，还能让 Lingent 整理碎片、回答笔记里的问题，或根据原文生成学习计划。

![摄影练习示例。两次拍摄分别记下车灯的光轨和水滴的轮廓，整理后的笔记按快门速度对比，并用编号标出原文。](docs/assets/shutter-notes.svg)

## 试着记下第一条

1. **先记录。** 在手机首页点「记录一条碎片…」。如果已经知道该放在哪篇笔记里，点「＋」新建一篇碎片笔记，直接往里面写。
2. **再归类。** [配置模型](android/README.md#使用-ai)后，在首页碎片面板点「整理」，勾选想要归档的条目并确认。暂时没想好去处的内容可以留在首页。
3. **写成笔记。** 打开碎片笔记点「整理」，在「笔记」页查看和编辑 Markdown 正文。原始记录仍保留在碎片列表里。

想自己排版，可以直接新建**笔记本**，用多页、图片和索引组织长文。需要按时跟进的事可以放进**待办列表**，设置重复规则和提醒。

## 在不同设备上使用

| 想做什么 | 从这里开始 |
| --- | --- |
| 在手机上记笔记 | [获取 APK](https://github.com/CaAlO22/LingBook/releases/latest)，支持 Android 8.0 及以上。在发布页的 Assets 中选择 `.apk` 文件 |
| 在 Windows 上编辑长文 | [运行桌面端](desktop/README.md)，了解分栏预览、PDF、快捷键和本地数据目录 |
| 用自己的模型整理和提问 | [配置模型与助理](android/README.md#使用-ai)，先测试连接，再选择要处理的内容 |
| 在手机和电脑之间同步 | [部署同步服务](server/README.md)，再按需选择[同步类别](android/README.md#云同步与备份) |
| 换机或保留副本 | [单篇导出](android/README.md#导入与导出) · [桌面数据](desktop/README.md#数据与备份) · [服务端备份](server/README.md#备份与恢复) |

**哪台设备负责主动整理？** 启用内容同步后，v7 协议让同一个同步库中的一台手机负责「灵记想说」，电脑端可以同步结果。你可以在手机上[查看或转移执行权](docs/architecture/agent-coordination.md)。升级时先更新服务端，再更新客户端。

> **数据会去哪里？** 本地记录无需配置模型或服务器。使用 AI 时，相关内容会发往你选择的模型服务。首页未收录碎片只保存在本机。同步模型配置可能传输 API Key。删除会随同步传播，请另存备份。

## 项目与开发

灵记的 [Web 原型](https://github.com/CaAlO22/LingBook/tree/36aa63cd4ffdea31617b68743f6ae94bb5621a01) 在 2025 年 12 月已有提交。2026 年 6 月，原生 Android 版发布 [v1.0.0](https://github.com/CaAlO22/LingBook/releases/tag/v1.0.0)。同年 12 月，桌面端和共享模块[并入同一仓库](https://github.com/CaAlO22/LingBook/commit/92dfd7fd7ddc2f01e0e14839e72faf5fe52db4cc)。

[文档索引](docs/README.md) · [从源码构建](docs/development/README.md) · [架构与代码导航](docs/architecture/README.md) · [开发计划](NEXT.md) · [版本记录](https://github.com/CaAlO22/LingBook/releases)
