# Android 待办与验收

[文档索引](docs/README.md) · [碎片回归](docs/development/README.md#首页碎片回归) · [v7 同步联调](docs/development/sync.md) · [真机导航待测](android/docs/compose/real-device-tests.md)

当前重点是稳定来源编号、离线保存系统分享和双设备同步验证。勾选前请按对应场景回归。01–03 已完成，保留在文末供后续改动复测。

## P1 · 让笔记值得长期保存

### 04　让来源编号始终指向同一条原文

碎片笔记增量整理每批都从 1 编号，旧正文的【#1】和本批的【#1】可能指向不同内容。将显示编号映射到稳定的碎片 ID，保留原文和记录时间。历史标注无法唯一还原时明确提示，避免猜测。

- [ ] 分两批各添加两条，连续整理后逐条核对四个来源。再执行重构、同步、导出和重新导入，仍能定位正确原文。导入生成新 ID 时一并重映射引用。

[增量与全量提示词](android/app/src/main/java/com/lingji/app/data/remote/LLMService.kt#L416) · [整理与写回](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L1096)

### 05　让系统分享可以先存本机

当前分享会进入 Lingent，未配置模型时提示填写接口地址、密钥和模型名后返回。建议提供「保存到本机」和「交给助理」两个动作，先让用户选去向。

- [ ] 新安装、无密钥、离线时，从其他应用分享文本或图片也能保存。退出来源应用、重启灵记后仍可读，保存过程不调用模型。
- [ ] 选择交给助理后才发送相关内容。模型调用失败时，本地副本可重试，分享内容不会重复导入。

[系统分享入口](android/app/src/main/java/com/lingji/app/MainActivity.kt#L266) · [分享处理](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L2195)

### 06　明确首页碎片的同步范围

同步页已标明笔记内的 `fragments` 随笔记同步，首页的 `home_fragments` 仅存本机。待双设备验证。

- [ ] 用两台设备分别验证两种碎片，核对实际行为和同步页文案是否一致。若扩展同步范围，先确定跨设备 ID、编辑冲突和删除规则，覆盖 Android、桌面与两套服务端的兼容测试。

[同步表](android/app/src/main/java/com/lingji/app/data/sync/SyncRepository.kt#L1460) · [首页数据表](android/app/src/main/java/com/lingji/app/data/db/entities/HomeFragmentEntity.kt) · [同步文案](android/app/src/main/res/values/strings.xml#L535)

## P2 · 降低使用和维护成本

- [ ] **简化首次使用。** 首页优先引导记录、整理和找回。助理说明改用可尝试的任务示例，工具名收进高级说明。让首次使用者不读文档就能完成一次本地记录和查找。[助理说明](android/app/src/main/res/values/strings.xml#L305)
- [ ] **拆分业务职责。** 从 [SubjectViewModel](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt) 提取首页碎片读写和整理流程，再分离会话、笔记编辑与待办。以 01–03 的回归场景验证模块边界，避免会话操作再次改动碎片表。

## 已完成 · P0 首页未收录碎片

2026-12-14 回归通过。会话与生成流程见 [ViewModel 测试](android/app/src/test/java/com/lingji/app/ui/viewmodel/HomeFragmentViewModelTest.kt)，模型返回、超时和中断通过模拟验证。MuMu Android 15 已运行 [面板测试](android/app/src/androidTest/java/com/lingji/app/ui/chat/HomeFragmentPanelTest.kt) 和 [Room 测试](android/app/src/androidTest/java/com/lingji/app/HomeFragmentPersistenceTest.kt)，另用两个测试进程先写后读同一独立库，核对顺序、原文、时间和归档目标。

### 01　会话和碎片分开管理

**已修复**　首页碎片由独立 DAO 管理。新建、切换和删除会话只重置聊天状态，已移除新对话的清空提示。主动删除碎片仍需在面板确认。

- [x] 分别新建会话、切换会话、删除当前和非当前会话。重启后 A、B 的内容、顺序和记录时间均不变。
- [x] 主动删除 A 后只剩 B，取消删除不改动任何记录。

[删除入口](android/app/src/main/java/com/lingji/app/ui/chat/LingentPage.kt#L996) · [删除会话](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L2078) · [重置会话](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L1552) · [确认文案](android/app/src/main/res/values/strings.xml#L509)

### 02　逐条保存，避免全表重写

**已修复**　首页和聚合页保留 Room 行 ID。追加时在事务中分配顺序，编辑和删除核对原始行，写入成功后才清空输入或关闭编辑框。

- [x] 连续快速提交 A、B、C 并编辑 B，重启后恰好三条，原始时间保留。两条相同文本可以独立删除。
- [x] 模拟插入失败、批量写入中断和列表刷新期间的编辑，旧记录完整，失败输入可重试。

[订阅](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L162) · [写入逻辑](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L2094) · [DAO](android/app/src/main/java/com/lingji/app/data/db/dao/HomeFragmentDao.kt) · [输入框](android/app/src/main/java/com/lingji/app/ui/chat/HomeChatSheet.kt#L113)

### 03　按实际归档结果移出碎片

**已修复**　提交时保留本批 ID、原文和时间。模型只返回目标建议，面板展示方案供用户勾选。每条归档独立使用 Room 事务，原文或目标已变时跳过，目标写入失败时回滚。

- [x] 发送失败、模型超时、停止生成、拒绝方案和只收到方案时，碎片均可继续编辑、重试。
- [x] 提交 A、B 后新增 C。只归档成功 A 时，首页保留 B、C。若生成期间编辑了 A，新内容也保留。
- [x] 重启后能核对每条归档的目标和原始时间，重复提交不会产生两份。

[整理方案](android/app/src/main/java/com/lingji/app/domain/model/HomeFragmentPlan.kt) · [确认归档](android/app/src/main/java/com/lingji/app/ui/viewmodel/SubjectViewModel.kt#L2163) · [面板](android/app/src/main/java/com/lingji/app/ui/chat/HomeChatSheet.kt#L410)
