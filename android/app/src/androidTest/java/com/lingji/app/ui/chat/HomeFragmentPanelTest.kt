package com.lingji.app.ui.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.lingji.app.data.db.entities.HomeFragmentEntity
import com.lingji.app.domain.model.FragmentAssignment
import com.lingji.app.domain.model.HomeFragmentPlan
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HomeFragmentPanelTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val a = HomeFragmentEntity(20, 0, "同文", 10)
    private val b = HomeFragmentEntity(30, 1, "同文", 20)
    private val rows = mutableStateOf(listOf(a, b))
    private val plan = mutableStateOf(emptyList<FragmentAssignment>())
    private var finish: ((Boolean) -> Unit)? = null
    private var edited: Pair<Long, String>? = null
    private var deleted: Long? = null
    private var selected: Set<Long>? = null

    private fun render() {
        rule.setContent {
            HomeChatSheet(
                fragments = rows.value, plan = plan.value, archiving = false,
                onRecord = { _, done -> finish = done },
                onDeleteFragment = { row, done -> deleted = row.id; done(true) },
                onEditFragment = { row, text, done -> edited = row.id to text; finish = done },
                onOrganizeFragments = {}, onConfirmPlan = { selected = it },
                onDismissPlan = { plan.value = emptyList() },
                notice = null, onNoticeShown = {}, onDismiss = {}
            )
        }
    }

    @Test fun failedRecordRetainsDraftAndSuccessClearsIt() {
        render()
        val input = rule.onNode(hasSetTextAction())
        input.performTextInput("待保存")
        rule.onNodeWithText("记录").performClick()
        rule.runOnIdle { finish!!(false) }
        input.assertTextContains("待保存")
        rule.onNodeWithText("记录").performClick()
        rule.runOnIdle { finish!!(true) }
        rule.onNodeWithText("待保存").assertDoesNotExist()
    }

    @Test fun editingSurvivesRefreshAndFailedSave() {
        render()
        rule.onAllNodesWithContentDescription("编辑")[1].performClick()
        val input = rule.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        input.performTextReplacement("新内容")
        rule.runOnIdle { rows.value = listOf(b) }
        rule.onNodeWithText("保存").performClick()
        rule.runOnIdle {
            assertEquals(b.id to "新内容", edited)
            finish!!(false)
        }
        input.assertTextContains("新内容")
        rule.onNodeWithText("保存").performClick()
        rule.runOnIdle { finish!!(true) }
        rule.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun deletionRequiresConfirmationAndTargetsTheSelectedDuplicate() {
        render()
        rule.onAllNodesWithContentDescription("删除")[1].performClick()
        rule.onNodeWithText("取消").performClick()
        rule.runOnIdle { assertNull(deleted) }
        rule.onAllNodesWithContentDescription("删除")[0].performClick()
        rule.onNode(hasText("删除") and hasClickAction()).performClick()
        rule.runOnIdle { assertEquals(a.id, deleted) }
    }

    @Test fun planExcludesChangedRowsAndLaterAdditions() {
        plan.value = HomeFragmentPlan(rows.value, emptyList()).parse("""["甲","乙"]""")
        rows.value = listOf(a, b.copy(content = "新内容"), HomeFragmentEntity(40, 2, "新增", 30))
        render()
        rule.onNodeWithText("原文已修改或移除，本次跳过").assertExists()
        rule.onNodeWithText("归档所选（1）").performClick()
        rule.runOnIdle { assertEquals(setOf(a.id), selected) }
    }
}
