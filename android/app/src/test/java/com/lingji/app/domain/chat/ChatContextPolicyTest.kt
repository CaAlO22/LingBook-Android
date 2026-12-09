package com.lingji.app.domain.chat

import com.lingji.agent.conversation.ChatContextPolicy
import com.lingji.agent.llm.ChatMessage
import com.lingji.agent.llm.ImageContentPart
import com.lingji.agent.llm.ImageUrl
import com.lingji.agent.llm.TextContentPart
import com.lingji.agent.llm.ToolCall
import com.lingji.agent.llm.ToolCallFunction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lingent 对话上下文与分支归属的回归测试。
 *
 * 覆盖线上反馈的场景：后台/定时消息（habit 确认问句、定时提醒到期行）落库后用户才回复，
 * 此时用户回复必须挂到那条后台消息所在的分支，且下一轮模型上下文必须包含它，
 * 否则模型只看到「记吧」两个字，会去接更早的一条汇报（表现为「回答接不上」）。
 *
 * Tree 复刻 home_messages 的 parent_id / active_leaf_id 语义
 * （见 HomeChatDao.appendProactiveMessage 与 insertMessageAndAdvanceLeaf），用于驱动规则函数。
 */
class ChatContextPolicyTest {

    private data class Row(val parent: String?, val role: String, val source: String)

    /** 会话树 + 活动 leaf；每次 append 都推进 leaf，与 DAO 的同事务行为一致。 */
    private inner class Tree {
        val rows = linkedMapOf<String, Row>()
        var leaf: String? = null

        /** 默认挂在当前 leaf 后（后台写入与正常发送都是这种）；toLeaf=false 模拟分支内的旁支写入。 */
        fun append(id: String, role: String, source: String = "", parent: String? = leaf, toLeaf: Boolean = true): String {
            rows[id] = Row(parent, role, source)
            if (toLeaf) leaf = id
            return id
        }

        /** 从某 leaf 回溯到根再反转，等价于 SubjectViewModel.resolvePath。 */
        fun path(fromLeaf: String? = leaf): List<String> {
            var current = fromLeaf ?: return emptyList()
            val out = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            while (seen.add(current)) {
                out.add(current)
                current = rows[current]?.parent ?: break
            }
            return out.asReversed()
        }

        /** 该 leaf 分支喂给模型的角色序列。 */
        fun modelRoles(fromLeaf: String? = leaf): List<String> = path(fromLeaf).mapNotNull { id ->
            val row = rows.getValue(id)
            ChatContextPolicy.modelRole(row.role, row.source, contextOnly = false)
        }

        /** 界面/落库 leaf 都可能是后台推进的，回复挂载点按规则决定。 */
        fun replyParent(currentLeaf: String?): String? = ChatContextPolicy.replyParent(
            currentLeaf = currentLeaf,
            persistedLeaf = leaf,
            pathFromPersistedLeaf = path(),
            visibleTailId = path(currentLeaf).lastOrNull() ?: path().lastOrNull()
        )
    }

    // ───────────── 上下文内容：可见即须入上下文 ─────────────

    @Test
    fun modelRole_proactiveSystemRowsEnterHistoryAsAssistant() {
        assertEquals("assistant", ChatContextPolicy.modelRole("system", "NOTICE", contextOnly = false))
        assertEquals("assistant", ChatContextPolicy.modelRole("system", "CONFIRM", contextOnly = false))
        assertEquals("assistant", ChatContextPolicy.modelRole("system", "CHAT", contextOnly = false))
        assertEquals("assistant", ChatContextPolicy.modelRole("assistant", "URGENT", contextOnly = false))
    }

    @Test
    fun modelRole_receiptFedAsUserInputAndOrdinarySystemStaysOut() {
        assertEquals("user", ChatContextPolicy.modelRole("system", "", contextOnly = true))
        assertEquals("user", ChatContextPolicy.modelRole("context_only", "", contextOnly = true))
        // 内部提示（人格、监督者说明等）与中间过程行继续不进上下文
        assertNull(ChatContextPolicy.modelRole("system", "", contextOnly = false))
        assertNull(ChatContextPolicy.modelRole("tool", "", contextOnly = false))
        assertNull(ChatContextPolicy.modelRole("note", "", contextOnly = false))
        assertEquals("user", ChatContextPolicy.modelRole("user", "", contextOnly = false))
        assertEquals("assistant", ChatContextPolicy.modelRole("assistant", "", contextOnly = false))
    }

    @Test
    fun history_afterScheduledConfirmation_containsTheQuestionTheUserRepliesTo() {
        val tree = Tree()
        // 当天稍早：一条到期提醒与它的汇报（原神签到）
        tree.append("n1", "system", "NOTICE")
        tree.append("a1", "assistant", "NOTICE")
        // dream 写入的待确认问句（system + CONFIRM），落库即推进 leaf
        tree.append("n2", "system", "CONFIRM")

        // 用户看到 n2 后回复「记吧」：必须挂在 n2 之后
        val parent = tree.replyParent(currentLeaf = "a1")
        assertEquals("确认问句所在分支", "n2", parent)

        tree.append("u1", "user", parent = parent)
        assertEquals(listOf("assistant", "assistant", "assistant", "user"), tree.modelRoles("u1"))
        assertTrue("提醒问句必须进入上下文", tree.path("u1").contains("n2"))
    }

    // ───────────── 后台写入与 leaf 归属 ─────────────

    @Test
    fun followsBackgroundLeaf_onlyWhenItExtendsCurrentBranch() {
        val tree = Tree()
        tree.append("n1", "system", "NOTICE")
        val seenLeaf = tree.leaf
        tree.append("a1", "assistant", "NOTICE")

        assertTrue(ChatContextPolicy.followsBackgroundLeaf(seenLeaf, tree.leaf, tree.path()))
        assertFalse("leaf 没变时无需跟随",
            ChatContextPolicy.followsBackgroundLeaf(tree.leaf, tree.leaf, tree.path()))
        assertFalse("后台 leaf 属于别的分支时不跟随",
            ChatContextPolicy.followsBackgroundLeaf("other", tree.leaf, tree.path()))
        assertFalse("会话里没有后台行",
            ChatContextPolicy.followsBackgroundLeaf(seenLeaf, null, emptyList()))
    }

    @Test
    fun replyParent_backgroundInsertCannotStealSwitchedBranch() {
        val tree = Tree()
        tree.append("u1", "user")
        tree.append("a1", "assistant")
        // 用户把版本切到 u1 的兄弟分支并停留在那里（内存 leaf = u2，不在 DB leaf 的路径上）
        tree.append("u2", "user", parent = "u1", toLeaf = false)
        val background = tree.append("p1", "system", "CHAT", parent = "a1")

        val parent = ChatContextPolicy.replyParent(
            currentLeaf = "u2", persistedLeaf = background,
            pathFromPersistedLeaf = tree.path(background), visibleTailId = "u2"
        )
        assertEquals("保持用户正在看的分支，后台消息不抢 leaf", "u2", parent)
    }

    @Test
    fun replyParent_neverDropsReplyIntoOrphanRoot() {
        val tree = Tree()
        tree.append("a1", "assistant", "NOTICE")

        // 刚进会话、内存 leaf 还没取到，DB leaf 也读失败：按界面最后一条气泡兜底
        val parent = ChatContextPolicy.replyParent(
            currentLeaf = null, persistedLeaf = null,
            pathFromPersistedLeaf = emptyList(), visibleTailId = tree.leaf
        )
        assertEquals(tree.leaf, parent)
        assertTrue("内存 leaf 缺失但 DB 有 leaf 时跟随 DB",
            ChatContextPolicy.followsBackgroundLeaf(null, tree.leaf, tree.path()))

        // 全新会话：三处都为空时才写根节点
        val fresh = Tree()
        assertNull(ChatContextPolicy.replyParent(null, null, emptyList(), null))
    }

    @Test
    fun turnAnswer_landsAfterReceiptWrittenDuringGeneration() {
        val tree = Tree()
        val user = tree.append("u1", "user")
        // 生成期间后台回执落库并推进 leaf
        val receipt = tree.append("r1", "context_only")

        val chainParent = ChatContextPolicy.replyParent(
            currentLeaf = user, persistedLeaf = receipt,
            pathFromPersistedLeaf = tree.path(receipt), visibleTailId = user
        )
        assertEquals("回答接在回执之后，不形成兄弟分支", receipt, chainParent)
    }

    // ───────────── 重新生成：旧答案 leaf 不是后台消息 ─────────────

    @Test
    fun regenerate_doesNotFollowTheSupersededLeafAndLandsAsSiblingVersion() {
        val tree = Tree()
        val user = tree.append("u1", "user")
        val old = tree.append("a1", "assistant")
        // 点「重新生成」：内存 leaf 退回用户消息，DB leaf 仍停在旧答案（重试故意不提前写库）
        val superseded = setOf(old) + tree.path(old) - user

        assertFalse("被替换的旧答案 leaf 不能跟随，否则旧答案重新挤回活动路径",
            ChatContextPolicy.followsBackgroundLeaf(user, old, tree.path(old), superseded))
        val chainParent = ChatContextPolicy.replyParent(
            currentLeaf = user, persistedLeaf = old,
            pathFromPersistedLeaf = tree.path(old), visibleTailId = user,
            supersededLeafIds = superseded
        )
        assertEquals("新答案应与旧答案同父，成为同一回合的兄弟版本", user, chainParent)
    }

    @Test
    fun regenerate_stillFollowsRealBackgroundRowsArrivingMidFlight() {
        val tree = Tree()
        val user = tree.append("u1", "user")
        val superseded = setOf(tree.append("a1", "assistant"))
        // 重试期间定时提醒/工作流回执照常落库并推进 leaf：这条必须继续跟随，否则它会掉出上下文
        val notice = tree.append("n1", "system", "NOTICE")

        assertTrue(ChatContextPolicy.followsBackgroundLeaf(user, notice, tree.path(notice), superseded))
        assertEquals(notice, ChatContextPolicy.replyParent(
            currentLeaf = user, persistedLeaf = notice,
            pathFromPersistedLeaf = tree.path(notice), visibleTailId = user,
            supersededLeafIds = superseded
        ))
    }

    // ───────────── 上游角色交替：连续同角色会 400 ─────────────

    @Test
    fun mergeConsecutiveRoles_proactiveChainBecomesOneAssistantTurn() {
        // 主动会话的真实形态：两条待确认问句 + 一条闲聊，全是灵记自己说的话
        val merged = ChatContextPolicy.mergeConsecutiveRoles(
            listOf(
                ChatMessage("assistant", "以后工作流里说打开「灵记」，都默认选 com.lingji.app 这个吗？"),
                ChatMessage("assistant", "打开「QQ」时默认就指 QQ 主应用吗？"),
                ChatMessage("assistant", "正定阵判别那条待办还挂着呢，今天顺手清掉？"),
                ChatMessage("user", "那给我讲解一下吧")
            )
        )

        assertEquals(2, merged.size)
        assertEquals("assistant", merged[0].role)
        assertEquals(
            "以后工作流里说打开「灵记」，都默认选 com.lingji.app 这个吗？\n\n" +
                "打开「QQ」时默认就指 QQ 主应用吗？\n\n" +
                "正定阵判别那条待办还挂着呢，今天顺手清掉？",
            merged[0].content
        )
        assertEquals("user", merged[1].role)
    }

    @Test
    fun mergeConsecutiveRoles_keepsToolCallPairsAndToolRows() {
        val call = ToolCall("call-1", function = ToolCallFunction("web_search", """{"query":"灵记"}"""))
        val messages = listOf(
            ChatMessage("assistant", "我搜一下", tool_calls = listOf(call)),
            ChatMessage("assistant", "这句不能并进带工具调用的那条"),
            ChatMessage("tool", "结果一", toolCallId = "call-1"),
            ChatMessage("tool", "结果二", toolCallId = "call-2")
        )

        assertEquals("工具调用与其结果必须成对，tool 行允许连续", messages, ChatContextPolicy.mergeConsecutiveRoles(messages))
    }

    @Test
    fun normalizeForRequest_preservesProactiveSpeakerAndIsIdempotent() {
        val answer = ChatMessage("assistant", "今天复盘一下？", reasoning_content = "旧思考")
        val input = listOf(ChatMessage("system", "系统提示"), answer, ChatMessage("user", "好"))
        val normalized = ChatContextPolicy.normalizeForRequest(input)

        assertEquals(listOf("system", "user", "assistant", "user"), normalized.map { it.role })
        assertEquals(answer, normalized[2])
        assertEquals(input.first(), normalized.first())
        assertEquals(input.last(), normalized.last())
        assertEquals(normalized, ChatContextPolicy.normalizeForRequest(normalized))
        assertEquals(3, input.size)
    }

    @Test
    fun normalizeForRequest_keepsToolPairsIntact() {
        val call = ToolCall("call-1", function = ToolCallFunction("list_todos", "{}"))
        val toolTurn = listOf(
            ChatMessage("assistant", null, tool_calls = listOf(call)),
            ChatMessage("tool", "结果", toolCallId = "call-1"),
            ChatMessage("assistant", "查好了"),
            ChatMessage("user", "好")
        )
        val normalized = ChatContextPolicy.normalizeForRequest(toolTurn)
        assertEquals("user", normalized.first().role)
        assertEquals(toolTurn, normalized.drop(1))
    }

    @Test
    fun normalizeForRequest_doesNotChangeOrdinaryConversation() {
        val ordinary = listOf(ChatMessage("system", "提示"), ChatMessage("user", "你好"), ChatMessage("assistant", "你好"))
        assertEquals(ordinary, ChatContextPolicy.normalizeForRequest(ordinary))
        assertTrue(ChatContextPolicy.normalizeForRequest(emptyList()).isEmpty())
        assertEquals(ordinary.take(1), ChatContextPolicy.normalizeForRequest(ordinary.take(1)))
    }

    @Test
    fun normalizeForRequest_mergesCurrentInputWithContextOnlyUser() {
        val normalized = ChatContextPolicy.normalizeForRequest(listOf(
            ChatMessage("system", "提示"),
            ChatMessage("user", "工作流回执"),
            ChatMessage("user", "继续")
        ))
        assertEquals(listOf("system", "user"), normalized.map { it.role })
        assertEquals("工作流回执\n\n继续", normalized.last().content)
    }

    @Test
    fun mergeConsecutiveRoles_keepsImagesWhenMerging() {
        val merged = ChatContextPolicy.mergeConsecutiveRoles(
            listOf(
                ChatMessage("user", listOf(TextContentPart(text = "看这张图"), ImageContentPart(imageUrl = ImageUrl("data:image/png;base64,x")))),
                ChatMessage("user", "再补一句")
            )
        )

        assertEquals(1, merged.size)
        val parts = merged[0].content as List<*>
        assertEquals(3, parts.size)
        assertTrue("文本要转成 text part 一起拼，不能丢图", parts.any { it is ImageContentPart })
    }
}
