package com.lingji.app.domain.workflow

import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.WorkflowRunDao
import com.lingji.app.data.db.entities.WorkflowRunMessageEntity
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.image.ConversationImageStore
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString
import kotlinx.coroutines.delay
import java.util.UUID

/** 节点执行的控制信号：go_next / abort / ask_user 触发后由编排器接管状态转移。 */
sealed interface NodeSignal {
    data class Next(val target: String, val handoff: String) : NodeSignal
    data class Aborted(val reason: String) : NodeSignal
    data class Paused(val question: String, val image: String?) : NodeSignal
}

/**
 * 节点内控制工具。每个节点一套实例，信号写入 [signal]，
 * 编排器在每轮工具调用后检查并结束节点循环。
 * [allowedTargets] 来自当前节点 Markdown 的 #下个节点名称，go_next 只能跳转其中目标。
 */
class NodeControlTools(
    private val runId: String,
    private val nodeIndex: Int,
    private val runDao: WorkflowRunDao,
    private val imageStore: ConversationImageStore,
    private val allowedTargets: List<String>
) {
    @Volatile
    var signal: NodeSignal? = null
        private set

    private suspend fun log(role: String, content: String, image: String? = null) {
        runDao.insertMessage(
            WorkflowRunMessageEntity(
                id = UUID.randomUUID().toString(),
                runId = runId,
                nodeIndex = nodeIndex,
                role = role,
                content = content,
                imageUri = image,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    fun tools(): List<Tool> = listOf(GoNext(), Abort(), AskUser(), Wait())

    private inner class GoNext : Tool {
        override val name = "go_next"
        override val description = "当前节点达成结束条件后，跳转到指定节点。node 必填且必须是本节点「下个节点名称」中列出的目标" +
            "（可选：${allowedTargets.joinToString(" / ")}）；传「结束」表示完成整个工作流。" +
            "handoff 必填：一两句话写清当前屏幕状态、目标节点需要知道的事实。未达成结束条件时禁止调用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "node" to buildJsonObject { "type" to "string"; "description" to "目标节点名称，或「结束」" }
                "handoff" to buildJsonObject { "type" to "string"; "description" to "交接摘要：当前屏幕状态 + 目标节点需知事实" }
            }
            "required" to buildJsonArray { +"node"; +"handoff" }
        }

        override suspend fun execute(params: JsonObject): String {
            val target = params.paramString("node") ?: return missingParameter("node")
            val handoff = params.paramString("handoff") ?: return missingParameter("handoff")
            if (target !in allowedTargets) {
                return com.lingji.app.domain.tool.toolError(
                    com.lingji.app.domain.tool.ToolErrorCode.INVALID_PARAMETER,
                    "「$target」不是本节点允许的跳转目标",
                    "allowed" to com.lingji.app.domain.tool.buildJsonArray { allowedTargets.forEach { +it } },
                    "suggestion" to "从 allowed 中选择目标节点重新调用"
                )
            }
            signal = NodeSignal.Next(target, handoff)
            log("system", "✓ 节点完成 → $target，交接：$handoff")
            return buildJsonObject { "success" to true; "next" to target }.toString()
        }
    }

    private inner class Abort : Tool {
        override val name = "abort"
        override val description = "终止整个工作流。当前节点换过策略仍无法推进、或遇到必须用户处理的情况时调用，reason 写清原因。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "reason" to buildJsonObject { "type" to "string"; "description" to "终止原因" }
            }
            "required" to buildJsonArray { +"reason" }
        }

        override suspend fun execute(params: JsonObject): String {
            val reason = params.paramString("reason") ?: return missingParameter("reason")
            signal = NodeSignal.Aborted(reason)
            log("system", "⏹ 工作流终止：$reason")
            return buildJsonObject { "success" to true; "note" to "工作流已终止" }.toString()
        }
    }

    private inner class AskUser : Tool {
        override val name = "ask_user"
        override val description = "向用户提问并暂停工作流，等待用户在执行页回答后继续。" +
            "需要用户决策、提供信息，或涉钱/发送/删除类动作前的确认，都用本工具。" +
            "image_number 可选：附一张已截取的屏幕截图（screenshot 返回的编号）帮助用户判断。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "question" to buildJsonObject { "type" to "string"; "description" to "要问用户的问题" }
                "image_number" to buildJsonObject { "type" to "integer"; "description" to "附带的截图编号（可选）" }
            }
            "required" to buildJsonArray { +"question" }
        }

        override suspend fun execute(params: JsonObject): String {
            val question = params.paramString("question") ?: return missingParameter("question")
            val image = params.paramInt("image_number")?.let { imageStore.getImage(it) }
            signal = NodeSignal.Paused(question, image)
            log("agent", question, image)
            return buildJsonObject { "success" to true; "note" to "已提问，工作流暂停等待用户回答" }.toString()
        }
    }

    private inner class Wait : Tool {
        override val name = "wait"
        override val description = "等待指定毫秒数（0–10000），用于等待应用启动、页面加载、动画结束。不要用它空转重试。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "ms" to buildJsonObject { "type" to "integer"; "description" to "等待毫秒数，最大 10000" }
            }
            "required" to buildJsonArray { +"ms" }
        }

        override suspend fun execute(params: JsonObject): String {
            val ms = (params.paramInt("ms") ?: 1000).coerceIn(0, 10000)
            delay(ms.toLong())
            return buildJsonObject { "success" to true; "waited_ms" to ms }.toString()
        }
    }
}