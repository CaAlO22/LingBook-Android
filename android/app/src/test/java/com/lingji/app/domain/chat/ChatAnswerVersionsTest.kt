package com.lingji.app.domain.chat

import com.lingji.agent.conversation.ChatAnswerVersions
import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.conversation.ChatTurnRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「重新生成 = 同一轮回答的多版本」纯 JVM 回归测试。
 *
 * 覆盖两件事：
 * 1. 修好之后重新生成写出的**兄弟形态**：界面只渲染选中版本，版本数递增，默认停在最新，切换不丢版本；
 * 2. 升级前已经平铺成两条回答的**链式历史数据**（旧答 → 新答）在只读归组下自愈成同一组，
 *    并且判定不可靠的行（工作流回执汇报、主动消息）不会被误合并。
 *
 * Tree 复刻 home_messages 的 parent_id / active_leaf_id 语义（见 HomeChatDao.insertMessagesAndAdvanceLeaf），
 * 只做树结构与规则断言，不碰 Room。
 */
class ChatAnswerVersionsTest {

    private class Tree {
        val rows = LinkedHashMap<String, ChatTurnRow>()
        var leaf: String? = null
        private var clock = 1000L

        /** 落一条行并把活动 leaf 推进到它（与 insertMessagesAndAdvanceLeaf 同事务的行为一致）。 */
        fun add(
            id: String,
            role: String,
            parent: String? = leaf,
            source: String = "",
            contextOnly: Boolean = false,
            advanceLeaf: Boolean = true
        ): String {
            rows[id] = ChatTurnRow(
                id = id, parentId = parent, role = role, timestamp = clock++,
                proactiveSource = source, contextOnly = contextOnly
            )
            if (advanceLeaf) leaf = id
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
        fun visiblePath(): List<String> {
            val hidden = ChatAnswerVersions.hiddenPathIds(all(), path())
            return path().filter { it !in hidden }
        }

        /** 当前选中版本在组内的序号与版本总数（对应界面上的 ‹ n/m ›）。 */
        fun versionBadge(answerId: String): Pair<Int, Int> {
            val anchor = ChatAnswerVersions.turnAnchorId(all(), answerId) ?: return 0 to 1
            val versions = ChatAnswerVersions.turnVersionIds(all(), anchor)
            return versions.indexOf(answerId).coerceAtLeast(0) to versions.size
        }
    }

    // ───────────── 修好之后的兄弟形态 ─────────────

    @Test
    fun regenerate_lands_as_sibling_version_not_below_the_old_answer() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        tree.add("a1", "assistant", parent = user)
        // 点「重新生成」：内存 leaf 退回用户消息，DB leaf 仍停在旧答案，并且重试故意不提前改库。
        // 这条旧 leaf 不是后台消息，必须靠 superseded 排除，否则新答案会被挂在旧答案下面（平铺）。
        val superseded = setOf("a1")
        val chainParent = ChatContextPolicy.replyParent(
            currentLeaf = user, persistedLeaf = "a1",
            pathFromPersistedLeaf = tree.path("a1"), visibleTailId = user,
            supersededLeafIds = superseded
        )
        assertEquals("新版本应与旧答案同父，成为兄弟版本", user, chainParent)
        assertFalse("重试期间不得跟随被替换的旧答案 leaf",
            ChatContextPolicy.followsBackgroundLeaf(user, "a1", tree.path("a1"), superseded))

        tree.add("a2", "assistant", parent = chainParent)
        assertEquals("界面只渲染选中版本", listOf("u1", "a2"), tree.visiblePath())
        assertEquals("版本数增加", 2, tree.versionBadge("a2").second)
        assertEquals("默认停在最新", 1, tree.versionBadge("a2").first)
    }

    @Test
    fun version_count_grows_and_newest_stays_selected_across_three_regenerations() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        var latest = tree.add("a1", "assistant", parent = user)
        assertEquals("首版：序号 0，共 1 版", 0 to 1, tree.versionBadge(latest))
        for (n in 2..4) {
            val answer = tree.add("a$n", "assistant", parent = user)
            latest = answer
            assertEquals("第 $n 次生成后版本数应为 $n", n, tree.versionBadge(latest).second)
            assertEquals("新回答默认被选中", n - 1, tree.versionBadge(latest).first)
            assertEquals("仍然只渲染一条回答", listOf("u1", latest), tree.visiblePath())
        }
    }

    @Test
    fun switching_versions_keeps_every_version_reachable() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        tree.add("a1", "assistant", parent = user)
        tree.add("a2", "assistant", parent = user)
        tree.add("a3", "assistant", parent = user)
        val versions = ChatAnswerVersions.turnVersionIds(tree.all(), user)
        assertEquals(listOf("a1", "a2", "a3"), versions)

        for (target in versions) {
            // 切版本等价于把活动 leaf 挪到那一版所在分支：兄弟形态下不需要遮挡任何子支
            val blocked = ChatAnswerVersions.blockedBranchIds(tree.all(), target, versions)
            assertEquals("兄弟版本之间不该互相遮挡", emptySet<String>(), blocked)
            val targetPath = tree.path(target)
            assertEquals("切到 $target 时只渲染该版本", listOf("u1", target),
                targetPath.filter { it !in ChatAnswerVersions.hiddenPathIds(tree.all(), targetPath) })
            assertEquals(versions.indexOf(target), tree.versionBadge(target).first)
        }
        assertEquals("切换不丢版本", 3, ChatAnswerVersions.turnVersionIds(tree.all(), user).size)
        assertEquals("不删任何行", 4, tree.rows.size)
    }

    // ───────────── 历史平铺数据的读侧自愈 ─────────────

    @Test
    fun legacy_chained_answers_collapse_into_one_switchable_group() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        // 旧版重新生成：新答案挂在旧答案下面，中间行也一起串成一条链
        tree.add("t1", "tool", parent = user)
        tree.add("a1", "assistant", parent = "t1")
        tree.add("t2", "tool", parent = "a1")
        tree.add("a2", "assistant", parent = "t2")

        assertEquals("两条回答属于同一回合", user, ChatAnswerVersions.turnAnchorId(tree.all(), "a2"))
        assertEquals(listOf("a1", "a2"), ChatAnswerVersions.turnVersionIds(tree.all(), user))
        assertEquals("旧版本连同它的中间行一起收起", setOf("t1", "a1"),
            ChatAnswerVersions.hiddenPathIds(tree.all(), tree.path()))
        assertEquals("升级后只看到一条回答", listOf("u1", "t2", "a2"), tree.visiblePath())
        assertEquals(1 to 2, tree.versionBadge("a2"))

        // 切回第 1 版：新版是旧版的后代，必须挡住通向新版的子支，否则下探立刻回到 a2
        val blocked = ChatAnswerVersions.blockedBranchIds(tree.all(), "a1", listOf("a1", "a2"))
        assertEquals(setOf("t2", "a2"), blocked)
        val oldPath = tree.path("a1")
        assertEquals(listOf("u1", "t1", "a1"),
            oldPath.filter { it !in ChatAnswerVersions.hiddenPathIds(tree.all(), oldPath) })
        assertEquals("切回旧版后仍显示 1/2", 0 to 2, tree.versionBadge("a1"))
        assertEquals("归组不删行", 5, tree.rows.size)
    }

    @Test
    fun legacy_grouping_survives_later_turns_and_is_idempotent() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        tree.add("a1", "assistant", parent = user)
        tree.add("a2", "assistant", parent = "a1")   // 旧版平铺：同轮的两个版本
        val u2 = tree.add("u2", "user", parent = "a2")
        tree.add("a3", "assistant", parent = "u2")

        val first = ChatAnswerVersions.hiddenPathIds(tree.all(), tree.path())
        assertEquals("只收旧版本，不动后续回合", setOf("a1"), first)
        assertEquals(listOf("u1", "a2", "u2", "a3"), tree.visiblePath())
        assertEquals("同一棵树重复计算结果一致（幂等）", first,
            ChatAnswerVersions.hiddenPathIds(tree.all(), tree.path()))
        assertEquals("后续回合锚在自己的用户消息上", u2, ChatAnswerVersions.turnAnchorId(tree.all(), "a3"))
        assertEquals(listOf("a3"), ChatAnswerVersions.turnVersionIds(tree.all(), u2))
    }

    // ───────────── 判不准就不合并 ─────────────

    @Test
    fun workflow_report_after_receipt_is_not_a_version_of_the_previous_answer() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        tree.add("a1", "assistant", parent = user)
        // 工作流结束回执（只进上下文的伪用户行）+ 自动汇报的回答
        val receipt = tree.add("r1", "context_only", parent = "a1", contextOnly = true)
        tree.add("a2", "assistant", parent = receipt)

        assertEquals("汇报轮锚在回执上", receipt, ChatAnswerVersions.turnAnchorId(tree.all(), "a2"))
        assertEquals("原回答轮锚在用户消息上", user, ChatAnswerVersions.turnAnchorId(tree.all(), "a1"))
        assertEquals("两行不算同一版本组", listOf("a1"), ChatAnswerVersions.turnVersionIds(tree.all(), user))
        assertEquals("两行都不收起（r1 是只进上下文的回执，界面上由可见性规则处理）",
            listOf("u1", "a1", "r1", "a2"), tree.visiblePath())
    }

    @Test
    fun proactive_bubbles_and_rows_without_user_ancestor_never_merge() {
        val tree = Tree()
        // 提醒收件箱：系统到期行 + 灵记的汇报，没有用户上文
        tree.add("n1", "system", parent = null, source = "NOTICE")
        tree.add("p1", "assistant", parent = "n1", source = "NOTICE")
        tree.add("p2", "assistant", parent = "p1", source = "NOTICE")
        assertTrue("带来源标记的行不算版本",
            ChatAnswerVersions.turnVersionIds(tree.all(), "n1").isEmpty())
        assertNull("上溯不到用户消息就不归组", ChatAnswerVersions.turnAnchorId(tree.all(), "p2"))
        assertEquals("主动消息保持平铺，绝不误合并", emptySet<String>(),
            ChatAnswerVersions.hiddenPathIds(tree.all(), tree.path()))
        assertEquals(listOf("n1", "p1", "p2"), tree.visiblePath())

        // 普通会话里混进一条带来源标记的 assistant：它是独立气泡，不是该轮的第二个版本
        val normal = Tree()
        val u = normal.add("u1", "user")
        normal.add("a1", "assistant", parent = u)
        normal.add("say", "assistant", parent = "a1", source = "CHAT", advanceLeaf = false)
        normal.add("a2", "assistant", parent = "a1")
        assertEquals(listOf("a1", "a2"), ChatAnswerVersions.turnVersionIds(normal.all(), u))
        assertEquals(setOf("a1"), ChatAnswerVersions.hiddenPathIds(normal.all(), normal.path()))
    }

    @Test
    fun blocked_branch_ids_only_cuts_descendant_versions() {
        val tree = Tree()
        val user = tree.add("u1", "user")
        tree.add("a1", "assistant", parent = user)
        tree.add("note", "note", parent = "a1")
        tree.add("a2", "assistant", parent = "note")
        tree.add("a3", "assistant", parent = user, advanceLeaf = false) // 修复后的兄弟版本

        assertEquals("链式新版要挡住", setOf("note", "a2"),
            ChatAnswerVersions.blockedBranchIds(tree.all(), "a1", listOf("a2", "a3")))
        assertEquals("兄弟新版不挡", emptySet<String>(),
            ChatAnswerVersions.blockedBranchIds(tree.all(), "a3", listOf("a1", "a2")))
        assertEquals("行不在树里时什么都不挡", emptySet<String>(),
            ChatAnswerVersions.blockedBranchIds(tree.all(), "missing", listOf("a1")))
    }
}
