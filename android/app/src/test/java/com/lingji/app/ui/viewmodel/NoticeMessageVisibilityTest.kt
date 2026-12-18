package com.lingji.app.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.workflow.WorkflowCompletionReport
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.agent.WorkflowReportNotifier
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.entities.HomeMessageEntity
import com.lingji.app.data.file.FileManager
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.workflow.WorkflowRunner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NoticeMessageVisibilityTest {
    private lateinit var viewModel: SubjectViewModel
    private val fileManager = mockk<FileManager>()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        val subjects = mockk<SubjectRepository> {
            every { getAllSubjects() } returns emptyFlow()
            every { getAllFolders() } returns emptyFlow()
        }
        val settings = mockk<SettingsRepository> {
            every { getSettings() } returns emptyFlow()
            every { getModelConfigs() } returns emptyFlow()
        }
        val dao = mockk<HomeChatDao> {
            every { observeUnreadProactiveCount() } returns emptyFlow()
        }
        val workflow = mockk<WorkflowRunner> {
            every { runStarted } returns MutableSharedFlow()
        }
        viewModel = SubjectViewModel(
            subjectRepository = subjects, settingsRepository = settings,
            llmService = mockk(), providerBalanceService = mockk(), agentService = mockk(),
            homeAgentService = mockk(), indexService = mockk(), fileManager = fileManager,
            homeFragmentDao = mockk { every { observe() } returns emptyFlow() },
            homeChatDao = dao, chatContentRepair = mockk(), notebookContentRepair = mockk(),
            conversationImageStore = mockk(), syncTombstoneDao = mockk(),
            agentRunStatusStore = AgentRunStatusStore(), workflowRunner = workflow,
            workflowReportNotifier = WorkflowReportNotifier(), dreamScheduler = mockk(),
            sayDeliveryCoordinator = mockk(), webSearchConfigStore = mockk(), webSearchGateway = mockk()
        )
    }

    @After
    fun tearDown() {
        viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun oldDueIsHiddenWithoutBreakingThePathOrTheNextReply() {
        val rows = listOf(
            message("due", "system", null, "NOTICE", "notice:night:due"),
            message("answer", "assistant", "due", "NOTICE", "notice:night:answer"),
            message("confirm", "system", "answer", "CONFIRM", "confirm:day:1"),
            message("chat", "system", "confirm", "CHAT", "chat:day:1"),
            message("urgent", "system", "chat", "URGENT", "urgent:day:1"),
            message("user", "user", "urgent"),
            message("receipt", WorkflowCompletionReport.CONTEXT_ONLY_ROLE, "user"),
            message("reply", "assistant", "receipt")
        )
        val before = rows.toList()
        val path = path(rows, "reply")
        assertEquals(rows, path)
        assertEquals(listOf("answer", "confirm", "chat", "urgent", "user", "reply"),
            visible(rows, "reply").map { it.id })
        val history = history(rows, path)
        assertEquals(listOf("assistant", "assistant", "assistant", "assistant", "user", "user", "assistant"),
            history.map { it.role })
        assertEquals(listOf("answer", "confirm", "chat", "urgent", "user", "receipt", "reply"),
            history.map { it.content })
        assertEquals(before, rows)
        assertEquals("due", rows[1].parent_id)
        assertEquals("reply", field("activeLeafId").get(viewModel))
    }

    @Test
    fun visibilityOnlyExcludesExactSystemDueKeysAndWorkflowReceipts() {
        val cases = listOf(
            Triple("system", "notice:x:due", false),
            Triple("system", "notice:due", false),
            Triple("assistant", "notice:x:due", true),
            Triple("user", "notice:x:due", true),
            Triple("System", "notice:x:due", true),
            Triple("system", "Notice:x:due", true),
            Triple("system", "notice:x:Due", true),
            Triple("system", "notice:x:due:extra", true),
            Triple("system", "other:notice:x:due", true),
            Triple("system", "confirm:x:due", true),
            Triple("system", "notice:x:answer", true),
            Triple("system", null, true),
            Triple("system", "", true)
        )
        cases.forEachIndexed { index, (role, key, expected) ->
            val row = message("case-$index", role, null, "NOTICE", key)
            assertEquals("$role / $key", expected, visible(listOf(row), row.id).isNotEmpty())
        }
        val receipt = message("legacy-receipt", "system", null)
            .copy(content = WorkflowCompletionReport.HEADER + "\n运行结束")
        assertTrue(visible(listOf(receipt), receipt.id).isEmpty())
        assertEquals("user", history(listOf(receipt), listOf(receipt)).single().role)
    }

    @Test
    fun dueDoesNotBecomeATurnVersion() {
        val rows = listOf(
            message("user", "user", null),
            message("due", "system", "user", "NOTICE", "notice:n:due"),
            message("answer", "assistant", "due", "NOTICE", "notice:n:answer"),
            message("alternate", "assistant", "user", "NOTICE", "notice:n2:answer")
        )
        val answer = visible(rows, "answer").last()
        assertEquals("answer", answer.id)
        assertEquals(2, answer.versionCount)
        assertEquals(0, answer.versionIndex)
        assertEquals(1, visible(rows, "alternate").last().versionIndex)
        assertEquals(listOf("user", "due", "answer"), path(rows, "answer").map { it.id })
    }

    @Test
    fun exportAlsoFiltersStaleUiRowsAndCountsOnlyVisibleMessages() = runTest {
        val rows = listOf(
            message("private-task", "system", null, "NOTICE", "notice:n:due"),
            message("answer", "assistant", "private-task", "NOTICE", "notice:n:answer"),
            message("confirm", "system", "answer", "CONFIRM", "confirm:day:1"),
            message("receipt", WorkflowCompletionReport.CONTEXT_ONLY_ROLE, "confirm"),
            message("legacy-receipt", "system", "receipt")
                .copy(content = WorkflowCompletionReport.HEADER + "\n回执正文")
        )
        @Suppress("UNCHECKED_CAST")
        val state = field("_uiState").get(viewModel) as MutableStateFlow<SubjectUiState>
        state.value = state.value.copy(homeMessages = rows.map {
            HomeChatMessage(id = it.id, role = it.role, content = it.content, eventKey = it.event_key)
        })
        val uri = mockk<Uri>()
        val exported = slot<String>()
        coEvery { fileManager.exportText(capture(exported), uri) } returns Unit
        var success: Boolean? = null
        viewModel.exportCurrentConversation(uri) { success = it }
        advanceUntilIdle()

        assertEquals(true, success)
        coVerify(exactly = 1) { fileManager.exportText(any(), uri) }
        assertTrue(exported.captured.contains("消息数：2"))
        assertTrue(exported.captured.contains("answer"))
        assertTrue(exported.captured.contains("confirm"))
        assertFalse(exported.captured.contains("private-task"))
        assertFalse(exported.captured.contains("receipt"))
        assertFalse(exported.captured.contains(WorkflowCompletionReport.HEADER))
    }

    private fun message(
        id: String, role: String, parent: String?, source: String = "", eventKey: String? = null
    ) = HomeMessageEntity(
        id = id, conversation_id = "c", role = role, content = id,
        tool_calls_json = null, timestamp = 1L, updatedAt = 1L, parent_id = parent,
        proactive_type = source, event_key = eventKey
    )

    private fun visible(rows: List<HomeMessageEntity>, leaf: String): List<HomeChatMessage> {
        field("activeLeafId").set(viewModel, leaf)
        return invoke("buildUiMessages", rows)
    }

    private fun path(rows: List<HomeMessageEntity>, leaf: String): List<HomeMessageEntity> =
        invoke("resolvePath", rows, leaf)

    private fun history(rows: List<HomeMessageEntity>, path: List<HomeMessageEntity>): List<ChatMessage> =
        invoke("rebuildAgentContext", rows, path)

    private fun field(name: String) = SubjectViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> invoke(name: String, vararg args: Any): T = SubjectViewModel::class.java.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }
        .apply { isAccessible = true }.invoke(viewModel, *args) as T
}
