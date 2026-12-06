package com.lingji.app.domain.chat

import com.lingji.agent.conversation.ChatAnswerVersions
import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.conversation.ChatInterruption
import com.lingji.agent.conversation.ChatTurnRow
import com.lingji.agent.loop.AgentInterruption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式被打断那半截回答在安卓消息树里的形态（home_messages 语义的纯 JVM 复刻）。
 *
 * 用户报的 bug：半截内容停在气泡上，再发一句就凭空消失，而且没进后续上下文。
 * 根因是这条 assistant 行从来没落库（见 AgentLoop 改动前的「被打断：不落库」），
 * 界面重建历史时无从取回。修复后它走的是一次正常回答的同一条写入路径，只是正文带标记，
 * 因此这里要盯住三件事：半截仍落库、新消息不覆盖它、下一轮历史里带得上它（含重试不重复）。
 *
 * Tree 复刻 `HomeChatDao.insertMessagesAndAdvanceLeaf` 的 parent_id / active_leaf_id 语义，
 * 只做树结构与规则断言，不碰 Room；共享层的半截交接与标记规则由 `shared/core` 的
 * `AgentInterruptionTest` 覆盖，两边合起来就是两端的完整链路。
 */
class ChatInterruptionTreeTest {

    private class Tree {
        val rows = LinkedHashMap<String, ChatTurnRow>()
        val contents = LinkedHashMap<String, String>()
        var leaf: String? = null
        private var clock = 1000L

        /** 落一条行并把活动 leaf 推进到它（与 insertMessagesAndAdvanceLeaf 同事务的行为一致）。 */
        fun add(id: String, role: String, parent: String? = leaf, content: String = ""): String {
            rows[id] = ChatTurnRow(id = id, parentId = parent, role = role, timestamp = clock++)
            contents[id] = content
            leaf = id
            return id
        }

        /** 从 leaf（或指定行）回溯到根再反转，等价于 SubjectViewModel.resolvePath。 */
        fun path(from: String? = leaf): List<String> {
            var current = from ?: return emptyList()
            val out = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            while (seen.add(current)) {
                out.add(current)
                current = rows[current]?.parentId ?: break
            }
            return out.asReversed()
        }

        fun all(): List<ChatTurnRow> = rows.values.toList()

        /** 活动路径上真正会被渲染的可见行（去掉被新版本取代的旧版本行）。 */
        fun visiblePath(): List<String> =
            path().filter { it !in ChatAnswerVersions.hiddenPathIds(all(), path()) }

        /**
         * 下一轮请求真正喂给模型的历史（角色 + 正文），等价于 ViewModel 里
         * 「路径行 → [ChatContextPolicy.modelRole] → content 原样带上」那一步。
         */
        fun modelHistory(path: List<String> = this.path()): List<Pair<String, String>> =
            path.mapNotNull { id ->
                val row = rows[id] ?: return@mapNotNull null
                val role = ChatContextPolicy.modelRole(row.role, row.proactiveSource, row.contextOnly)
                role?.let { it to contents[id].orEmpty() }
            }
    }

    /** 界面正在显示的那条路径末端：新消息挂它后面，绝不能挂回 null（那会开一个新根、整段历史消失）。 */
    private fun chainParent(tree: Tree, currentLeaf: String?): String? = ChatContextPolicy.replyParent(
        currentLeaf = currentLeaf,
        persistedLeaf = tree.leaf,
        pathFromPersistedLeaf = tree.path(),
        visibleTailId = tree.path().lastOrNull()
    )

    private val partial = "灵记的历史可以追溯到三个版本，第一个"

    // ───────────── 中断后半截仍落库 ─────────────

    @Test
    fun interrupted_half_lands_as_a_normal_assistant_row() {
        val info = AgentInterruption(partial = partial, reason = "已停止生成")
        assertTrue("有半截正文就该落库", info.worthPersisting(intermediateRows = 1))
        val content = ChatInterruption.mark(info.partial, info.reason)

        val tree = Tree()
        val user = tree.add("u1", "user", content = "讲讲灵记的版本")
        tree.add("t1", "tool", parent = user, content = "查询版本表")
        val half = tree.add("a1", "assistant", parent = user, content = content)

        assertEquals(user, tree.rows[half]!!.parentId)
        assertEquals("半截就是一条普通回答行：不需要新角色、新列或迁移", true, ChatAnswerVersions.isAnswerRow(tree.rows[half]!!))
        assertEquals(listOf("user", "assistant"), tree.modelHistory(tree.path(half)).map { it.first })
        // 过程行（tool）不进上下文，半截进：所以不会和过程记录重复一遍
        assertEquals(content, tree.modelHistory(tree.path(half)).last().second)
    }

    @Test
    fun a_turn_with_nothing_said_is_not_persisted_as_a_fake_half_answer() {
        val blank = AgentInterruption(partial = "", reason = "API Key 无效")

        assertFalse("一个字没吐 + 没有中间行：不写只有标记的空回答", blank.worthPersisting(intermediateRows = 0))
        assertTrue("已经调过工具就要留下过程", blank.worthPersisting(intermediateRows = 1))
    }

    // ───────────── 新消息不覆盖旧半截 ─────────────

    @Test
    fun next_message_chains_under_the_half_answer_without_touching_it() {
        val tree = Tree()
        tree.add("u1", "user", content = "讲讲灵记的版本")
        val half = tree.add("a1", "assistant", content = ChatInterruption.mark(partial, "已停止生成"))
        val halfRow = tree.rows[half]!!
        val halfContent = tree.contents[half]!!

        tree.add("u2", "user", parent = chainParent(tree, currentLeaf = half), content = "接着说")

        assertEquals("新提问接在半截后面", half, tree.rows["u2"]!!.parentId)
        assertEquals("半截行原样留在树上，不被覆盖也不被删", halfRow, tree.rows[half])
        assertEquals(halfContent, tree.contents[half])
        assertEquals(listOf("u1", "a1", "u2"), tree.path())
        assertEquals("半截仍在活动路径上，界面和上下文都读得到", listOf("user", "assistant", "user"), tree.modelHistory().map { it.first })
        assertTrue(ChatInterruption.isInterrupted(tree.modelHistory()[1].second))
        assertEquals(partial, ChatInterruption.strip(tree.modelHistory()[1].second))
    }

    @Test
    fun an_interruption_does_not_reopen_the_root_of_the_conversation() {
        val tree = Tree()
        tree.add("u1", "user")
        val half = tree.add("a1", "assistant")

        assertEquals(half, chainParent(tree, currentLeaf = half))
        // 内存里没有 leaf 时用界面最后一条气泡兜底，绝不返回 null 开新根
        assertEquals(half, ChatContextPolicy.replyParent(null, half, tree.path(), half))
        assertEquals(half, ChatContextPolicy.replyParent(half, null, emptyList(), half))
    }

    // ───────────── 重试不重复、不弄乱版本 ─────────────

    @Test
    fun regenerate_after_an_interruption_versions_the_half_answer() {
        val tree = Tree()
        val user = tree.add("u1", "user", content = "讲讲版本")
        val half = tree.add("a1", "assistant", parent = user, content = ChatInterruption.mark("说到第二个版本", "连接被重置"))
        // 点「重新生成」：内存 leaf 退回用户消息，DB leaf 仍停在半截，且重试故意不提前改库
        val superseded = setOf(half)
        val chainParent = ChatContextPolicy.replyParent(
            currentLeaf = user, persistedLeaf = half,
            pathFromPersistedLeaf = tree.path(half), visibleTailId = user,
            supersededLeafIds = superseded
        )
        assertEquals("新版与半截同父，成为兄弟版本", user, chainParent)

        tree.add("t2", "tool", parent = chainParent, content = "重新查询")
        tree.add("a2", "assistant", parent = "t2", content = "这次写完了，一共三个版本。")

        assertEquals("界面只渲染新版（连同它自己的工具行）", listOf("u1", "t2", "a2"), tree.visiblePath())
        assertFalse("半截与新版是兄弟分支，不会同时落在活动路径上平铺", tree.path().contains(half))
        assertEquals(listOf(half, "a2"), ChatAnswerVersions.turnVersionIds(tree.all(), user))
        assertEquals("不删任何行", 4, tree.rows.size)

        // 切回半截那一版：新版分支的过程行不该混进来
        val oldPath = tree.path(half)
        assertEquals(listOf("u1", half), oldPath.filter { it !in ChatAnswerVersions.hiddenPathIds(tree.all(), oldPath) })
        assertEquals(listOf("user", "assistant"), tree.modelHistory(oldPath).map { it.first })
        assertTrue(ChatInterruption.isInterrupted(tree.modelHistory(oldPath).last().second))
    }

    @Test
    fun a_new_turn_after_the_half_answer_keeps_both_turns_in_history() {
        val tree = Tree()
        tree.add("u1", "user", content = "讲讲版本")
        val half = tree.add("a1", "assistant", content = ChatInterruption.mark("说到一半", "已停止生成"))
        tree.add("u2", "user", parent = chainParent(tree, half), content = "继续")
        tree.add("a2", "assistant", parent = chainParent(tree, "u2"), content = "接着说完的答案。")

        assertEquals(
            listOf("user" to "讲讲版本", "assistant" to ChatInterruption.mark("说到一半", "已停止生成"), "user" to "继续", "assistant" to "接着说完的答案。"),
            tree.modelHistory()
        )
        // 上一轮的半截不会被下一轮覆盖，也不会被当成同一版的重复内容
        assertEquals(2, tree.rows.values.count { it.role == "assistant" })
        assertFalse(ChatInterruption.isInterrupted(tree.contents["a2"]!!))
    }
}
