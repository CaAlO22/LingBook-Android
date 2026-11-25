package com.lingji.app.ui.viewmodel

import com.lingji.app.data.db.entities.HomeConversationEntity
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.Folder
import com.lingji.app.domain.model.HomeItem
import com.lingji.app.domain.model.ModelConfig
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.orderIndex
import com.lingji.app.ui.components.ChatMode

data class HomeChatMessage(
    val role: String,
    val content: String,
    val toolCallsJson: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

data class HomeFragmentData(
    val content: String,
    val timestamp: Long? = null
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
    val isSettingsOpen: Boolean = false,
    val processingLastUpdate: Long? = null,
    val aiErrorMessage: String? = null,
    val aiWarningMessage: String? = null,
    /** 模型思考内容（仅用于 AI 运行岛展示，不写入最终生成内容）。 */
    val aiIslandReasoning: String = "",
    /** 供 AI 运行岛展示的最新文本行（按换行拆分），包含普通输出与思考内容。 */
    val aiIslandLines: List<AiIslandLine> = emptyList(),
    /** 各碎片笔记与 AI 的对话历史，按 subjectId 索引；退出笔记后仍保留。 */
    val noteChatHistories: Map<String, List<Pair<String, String>>> = emptyMap(),
    // Home chat state
    val homeChatExpanded: Boolean = false,
    val homeChatMode: ChatMode = ChatMode.FRAGMENT,
    val homeCurrentConversationId: String? = null,
    val homeConversations: List<HomeConversationEntity> = emptyList(),
    val homeMessages: List<HomeChatMessage> = emptyList(),
    val homeStreamLine: String = "",
    val homeIsLoading: Boolean = false,
    /** 碎片输入模式下收集的碎片列表。 */
    val homeFragments: List<HomeFragmentData> = emptyList(),
    val folders: List<Folder> = emptyList(),
    val currentFolderId: String? = null,
) {
    val currentSubject: Subject? get() = subjects.find { it.id == currentSubjectId }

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
            val noteItems = subjects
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
        val noteItems = subjects.filter { it.folderId == folderId }.map { HomeItem.NoteItem(it) }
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
 */
data class AiIslandLine(
    val text: String,
    val isReasoning: Boolean = false
)
