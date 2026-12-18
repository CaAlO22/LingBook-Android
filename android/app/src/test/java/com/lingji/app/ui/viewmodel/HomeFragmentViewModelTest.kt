package com.lingji.app.ui.viewmodel

import androidx.lifecycle.viewModelScope
import com.lingji.app.R
import com.lingji.app.data.agent.AgentRunStatusStore
import com.lingji.app.data.agent.WorkflowReportNotifier
import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.data.db.dao.HomeFragmentDao
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.data.remote.LLMService
import com.lingji.app.data.repository.SettingsRepository
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.AISettings
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.workflow.WorkflowRunner
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class HomeFragmentViewModelTest {
    private val a = HomeFragmentEntity(31, 0, "A", 101)
    private val b = HomeFragmentEntity(65, 1, "B", 102)
    private val rows = MutableStateFlow(listOf(a, b))
    private val dao = mockk<HomeFragmentDao> { every { observe() } returns rows }
    private val llm = mockk<LLMService>()
    private lateinit var vm: SubjectViewModel
    private val state get() = vm.uiState.value

    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        val subjects = mockk<SubjectRepository> {
            every { getAllSubjects() } returns flowOf(listOf(
                Subject(title = "待办", type = SubjectType.TODO),
                Subject(id = "note", title = "笔记")
            ))
            every { getAllFolders() } returns flowOf(emptyList())
        }
        val settings = mockk<SettingsRepository> {
            every { getSettings() } returns flowOf(AISettings(baseUrl = "test", apiKey = "test", modelName = "test"))
            every { getModelConfigs() } returns flowOf(emptyList())
        }
        val chat = mockk<HomeChatDao>(relaxed = true) {
            every { observeUnreadProactiveCount() } returns emptyFlow()
            coEvery { getConversationById(any()) } returns null
            coEvery { getMessageIds(any()) } returns emptyList()
            every { getMessages(any()) } returns emptyFlow()
        }
        val workflow = mockk<WorkflowRunner>(relaxed = true) {
            every { runStarted } returns MutableSharedFlow()
        }
        vm = SubjectViewModel(
            subjectRepository = subjects, settingsRepository = settings, llmService = llm,
            providerBalanceService = mockk(), agentService = mockk(), homeAgentService = mockk(),
            indexService = mockk(), fileManager = mockk(), homeFragmentDao = dao, homeChatDao = chat,
            chatContentRepair = mockk(relaxed = true), notebookContentRepair = mockk(),
            conversationImageStore = mockk(relaxed = true), syncTombstoneDao = mockk(relaxed = true),
            agentRunStatusStore = AgentRunStatusStore(), workflowRunner = workflow,
            workflowReportNotifier = WorkflowReportNotifier(), dreamScheduler = mockk(),
            sayDeliveryCoordinator = mockk(), webSearchConfigStore = mockk(relaxed = true),
            webSearchGateway = mockk()
        )
    }

    @After fun cleanup() {
        vm.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun conversationsDoNotTouchRows() = runTest {
        advanceUntilIdle()
        vm.loadConversation("one")
        advanceUntilIdle()
        vm.loadConversation("two")
        advanceUntilIdle()
        vm.deleteConversation("one")
        advanceUntilIdle()
        assertEquals("two", state.homeCurrentConversationId)
        vm.deleteConversation("two")
        advanceUntilIdle()
        assertNull(state.homeCurrentConversationId)
        vm.startNewConversation()
        advanceUntilIdle()
        assertEquals(listOf(a, b), state.homeFragments)
        verify { dao.observe() }
        confirmVerified(dao)
    }

    @Test fun writesUseOriginalIdsAndReportFailuresBeforeDraftIsConsumed() = runTest {
        advanceUntilIdle()
        val results = mutableListOf<Boolean>()
        coEvery { dao.append("C", any()) } throws IOException() andThen 90L
        coEvery { dao.edit(b.id, "B", "B2") } returns 1
        vm.addHomeFragment("C") { results.add(it) }
        assertTrue(results.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(false), results)
        assertEquals(listOf(a, b), state.homeFragments)
        rows.value = listOf(b)
        advanceUntilIdle()
        vm.updateHomeFragment(b, "B2") { results.add(it) }
        vm.addHomeFragment("C") { results.add(it) }
        advanceUntilIdle()
        assertEquals(listOf(false, true, true), results)
        coVerify(exactly = 1) { dao.edit(65, "B", "B2") }
    }

    @Test fun requestFailureTimeoutMalformedPlanStopAndRejectionLeaveOriginals() = runTest {
        advanceUntilIdle()
        coEvery { llm.streamGenerate(any(), any(), any(), any(), any(), any(), any()) } throws
            IOException() andThenThrows SocketTimeoutException() andThen "[1]" andThen "[1,2]" andThen "[1,1]"
        repeat(4) {
            vm.organizeHomeFragments("归类")
            advanceUntilIdle()
            assertTrue(state.fragmentPlan.isEmpty())
            assertEquals(R.string.fragment_plan_failed, state.fragmentNotice)
            vm.clearFragmentNotice()
        }
        vm.organizeHomeFragments("归类")
        advanceUntilIdle()
        assertEquals(2, state.fragmentPlan.size)
        vm.dismissFragmentPlan()
        coEvery { llm.streamGenerate(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            awaitCancellation()
        }
        vm.organizeHomeFragments("归类")
        runCurrent()
        assertTrue(state.isProcessing)
        vm.stopAiProcessing()
        advanceUntilIdle()
        assertFalse(state.isProcessing)
        assertTrue(state.fragmentPlan.isEmpty())
        assertEquals(listOf(a, b), state.homeFragments)
        verify { dao.observe() }
        confirmVerified(dao)
    }

    @Test fun onlyConfirmedSnapshotIsSubmittedOnceEvenAfterRefresh() = runTest {
        advanceUntilIdle()
        val answer = CompletableDeferred<String>()
        coEvery { llm.streamGenerate(any(), any(), any(), any(), any(), any(), any()) } coAnswers { answer.await() }
        vm.organizeHomeFragments("归类")
        runCurrent()
        rows.value = listOf(a, b.copy(content = "B2"), HomeFragmentEntity(78, 2, "C", 103))
        answer.complete("""[1,"新笔记"]""")
        advanceUntilIdle()
        val plan = state.fragmentPlan
        assertEquals(listOf(a, b), plan.map { it.source })
        assertEquals("note", plan.first().target.id)
        assertTrue(plan.last().target.create)
        coVerify(exactly = 0) { dao.archive(any()) }
        coEvery { dao.archive(plan.first()) } returns true
        coEvery { dao.archive(plan.last()) } throws IOException()
        repeat(2) { vm.confirmFragmentPlan(setOf(31L, 65L, 78L)) }
        advanceUntilIdle()
        coVerifySequence { dao.observe(); dao.archive(plan.first()); dao.archive(plan.last()) }
        assertEquals(R.string.fragment_archive_incomplete, state.fragmentNotice)
        assertTrue(state.fragmentPlan.isEmpty())
        assertFalse(state.archivingFragments)
    }
}
