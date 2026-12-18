package com.lingji.app.ui.viewmodel

import com.lingji.agent.search.WebCitation
import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.FragmentAssignment
import com.lingji.app.domain.model.HomeItem
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.isTempTodoSubject
import com.lingji.app.domain.model.orderIndex
import com.lingji.app.ui.components.ChatMode

data class HomeChatMessage(
    val role: String,
    val content: String,
    val toolCallsJson: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    /** 消息树：落库消息 id；流式期间的临时消息为 null（不提供操作）。 */
    val id: String? = null,
    /** 版本导航：当前分支在兄弟版本中的序号（0 基）。 */
    val versionIndex: Int = 0,
    /** 版本导航：兄弟版本总数；1 表示无其他版本。 */
    val versionCount: Int = 1,
    /**
     * 版本导航：本条消息所属的版本组锚点（回答取所属回合的用户消息 id，用户消息取父行 id）。
     * 切换版本后气泡 id 会变，界面要靠它把滚动位置留在同一组版本上，而不是靠气泡 id。
     */
    val versionAnchorId: String? = null,
    /** 该消息所属 agent 回合是否含工具调用（重试时提示副作用不回滚）。 */
    val turnHasTools: Boolean = false,
    /** 主动消息没有用户祖先；仅限制这类消息的重试，不禁用同会话普通消息操作。 */
    val isProactive: Boolean = false,
    /** 结构化来源：PASSIVE / CHAT / URGENT / NOTICE。 */
    val proactiveType: String = "",
    /** 主动级别：CHAT / URGENT / SYSTEM。 */
    val proactiveLevel: String = "",
    /** 稳定事件键，用于「这条不紧急」反馈与去重。 */
    val eventKey: String? = null,
    /**
     * 本轮回答引用到的网页链接（来自 `web_search` 的真实返回值，共享层去重挑选）。
     * 空表示本轮没搜索或没有可信链接 → 气泡末尾不显示引用段。
     */
    val citations: List<WebCitation> = emptyList(),
    /** 本轮实测的思考毫秒数；0 表示没开启思考 → 气泡不显示「思考 xx 秒」。 */
    val thinkingMillis: Long = 0
)

data class SubjectUiState(
    val subjects: List<Subject> = emptyList(),
    val currentSubjectId: String? = null,
    val settings: AISettings = AISettings(),
    /** 用户添加的模型配置，主模型与辅助模型从该列表中选择。 */
    val modelConfigs: List<ModelConfig> = emptyList(),
    val isProcessing: Boolean = false,
    val processingMessage: String? = null,
    val processingStreamLine: String = "",
    /** 手机操控工作流是否正在执行；执行时 AI 岛展示【任务】中的【节点】。 */
    val workflowRunning: Boolean = false,
    val workflowTaskName: String = "",
    val workflowNodeName: String = "",
    /** 工作流最近一步的耗时等细节，例如「截屏延时 1.2s」。 */
    val workflowDetail: String = "",
    /** 工作流当前节点模型的思考最新一行（运行岛灰色斜体展示）。 */
    val workflowReasoningLine: String = "",
    /** 工作流当前节点模型输出的最新一行。 */
    val workflowOutputLine: String = "",
    val isSettingsOpen: Boolean = false,
    val processingLastUpdate: Long? = null,
    val aiErrorMessage: String? = null,
    val aiWarningMessage: String? = null,
    /** 模型思考内容（仅用于 AI 运行岛展示，不写入最终生成内容）。 */
    val aiIslandReasoning: String = "",
    /** 供 AI 运行岛展示的文本行，按到达顺序排列（思考行与工具行/正文行交错在同一条时间线上）。 */
    val aiIslandLines: List<AiIslandLine> = emptyList(),
    /** 各碎片笔记与 AI 的对话历史，按 subjectId 索引；退出笔记后仍保留。 */
    val noteChatHistories: Map<String, List<Pair<String, String>>> = emptyMap(),
    // Home chat state
    val homeChatExpanded: Boolean = false,
    val homeChatMode: ChatMode = ChatMode.FRAGMENT,
    /** 请求跳转到 Lingent 页的递增计数器（通知直达、系统分享等场景）。 */
    val lingentNavRequest: Int = 0,
    /**
     * 信息岛：点待办提醒通知进聚合页后定位分区的递增计数器（0 表示没有请求）。
     * 只增不复位——聚合页可能还没进入组合（首次冷启动、刚从别的页返回），复位会把定位吞掉。
     */
    val aggregationFocusRequest: Int = 0,
    /** 定位分区：临时代办 / 未完成待办，与提醒通知携带的值一致。 */
    val aggregationFocusSection: String = "temp",
    /** 定位条目：单条待办提醒的条目 id，整表提醒为 null。 */
    val aggregationFocusItemId: String? = null,
    val homeCurrentConversationId: String? = null,
    val homeConversations: List<HomeConversationEntity> = emptyList(),
    val homeMessages: List<HomeChatMessage> = emptyList(),
    val homeStreamLine: String = "",
    /**
     * 正在生成的这条回答累计到的实测思考毫秒数（共享层每个推理增量都在刷新）。
     *
     * 只在「回合开始」归零：回合中途发言把流式行清空时保留累计值，
     * 因为同一次运行的思考时长是整回合累计的。
     */
    val homeThinkingMillis: Long = 0L,
    val homeIsLoading: Boolean = false,
    /** Lingent 胶囊未读点：只统计主动会话中的主动消息。 */
    val unreadProactiveCount: Int = 0,
    /** 碎片输入模式下收集的碎片列表。 */
    val homeFragments: List<HomeFragmentEntity> = emptyList(),
    val fragmentPlan: List<FragmentAssignment> = emptyList(),
    val archivingFragments: Boolean = false,
    val fragmentNotice: Int? = null,
    val folders: List<Folder> = emptyList(),
    val currentFolderId: String? = null,
) {
    val currentSubject: Subject? get() = subjects.find { it.id == currentSubjectId }

    /**
     * 笔记列表应展示的笔记：排除聚合页临时代办的载体笔记。
     *
     * 临时代办在数据上仍是普通待办笔记（[subjects] 保留它，Agent 工具与提醒调度都照常工作），
     * 只在展示层过滤，避免这篇"用户没建过"的笔记挤进笔记网格。
     */
    val visibleSubjects: List<Subject> get() = subjects.filterNot { it.isTempTodoSubject() }

    /**
     * 首页展示项：合并顶层文件夹与无文件夹归属的碎片笔记，按 orderIndex 降序排列。
     *
     * 注意：`parentId` / `folderId` 指向的文件夹若已不存在（跨设备导入的笔记、文件夹被异常删除等），
     * 该内容会回落到首页展示，避免"既不在任何文件夹里、也不在首页"而彻底不可见。
     */
    val homeItems: List<HomeItem>
        get() {
            val folderIds = folders.mapTo(mutableSetOf()) { it.id }
            val folderItems = folders
                .filter { it.parentId == null || it.parentId !in folderIds }
                .map { folder ->
                    HomeItem.FolderItem(
                        folder = folder,
                        noteCount = subjects.count { it.folderId == folder.id },
                        subfolderCount = folders.count { it.parentId == folder.id }
                    )
                }
            val noteItems = visibleSubjects
                .filter { it.folderId == null || it.folderId !in folderIds }
                .map { HomeItem.NoteItem(it) }
            return (folderItems + noteItems).sortedByDescending { it.orderIndex }
        }

    /** 信息岛：文件夹内容——直接子文件夹与直接笔记共用一套展示顺序。 */
    fun folderContents(folderId: String): List<HomeItem> {
        val childFolders = folders.filter { it.parentId == folderId }
        val folderItems = childFolders.map { folder ->
            HomeItem.FolderItem(
                folder = folder,
                noteCount = subjects.count { it.folderId == folder.id },
                subfolderCount = folders.count { it.parentId == folder.id }
            )
        }
        // 临时代办笔记正常不会进文件夹（不在笔记列表里，也就无从拖动），这里同样过滤兜底。
        val noteItems = visibleSubjects.filter { it.folderId == folderId }.map { HomeItem.NoteItem(it) }
        return (folderItems + noteItems).sortedByDescending { it.orderIndex }
    }

    /**
     * 信息岛：文件夹嵌套防环——目标不能是自身，也不能是自身的子孙。
     */
    fun canMoveFolderInto(folderId: String, targetFolderId: String): Boolean {
        if (folderId == targetFolderId) return false
        val byId = folders.associateBy { it.id }
        var cursor: String? = targetFolderId
        var guard = folders.size + 1
        while (cursor != null && guard-- > 0) {
            if (cursor == folderId) return false
            cursor = byId[cursor]?.parentId
        }
        return true
    }
}

/**
 * AI 运行岛展示的一行文本。
 *
 * @param text 行文本。
 * @param isReasoning 是否为模型思考内容；思考内容只在岛上展示，不会写入最终生成结果。
 * @param streaming 该行还在接收流式增量（后面没有再来换行），同通道的下一段增量会续写这一行；
 *                  为 false 表示已经写完，只读展示，不参与续写。
 */
data class AiIslandLine(
    val text: String,
    val isReasoning: Boolean = false,
    val streaming: Boolean = false
)
