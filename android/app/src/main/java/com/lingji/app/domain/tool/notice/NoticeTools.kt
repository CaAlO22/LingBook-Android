package com.lingji.app.domain.tool.notice

import android.content.Context
import com.google.gson.JsonObject
import com.lingji.app.data.db.dao.AgentNoticeDao
import com.lingji.app.data.db.entities.AgentNoticeEntity
import com.lingji.app.data.reminder.NoticePermissionHelper
import com.lingji.app.data.reminder.NoticeScheduler
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.objectNotFound
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 助理定时通知工具。target=user 到点发系统通知；target=self 到点唤醒 agent 执行，
 * 受系统后台限制时保持 pending，下次打开应用补执行。
 */
object NoticeTools {

    private val TIME_PATTERNS = listOf(
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm",
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd HH:mm"
    )

    private fun parseTime(text: String): Long? {
        for (pattern in TIME_PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.getDefault())
            format.isLenient = false
            val parsed = runCatching { format.parse(text) }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return null
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

    fun create(dao: AgentNoticeDao, scheduler: NoticeScheduler, context: Context): List<Tool> = listOf(
        CreateNotice(dao, scheduler, context),
        ListNotices(dao),
        CancelNotice(dao, scheduler)
    )

    private class CreateNotice(
        private val dao: AgentNoticeDao,
        private val scheduler: NoticeScheduler,
        private val context: Context
    ) : Tool {
        override val name = "notice"
        override val description =
            "设定一条一次性定时通知。target=user：到点给用户发系统通知；" +
                "target=self：到点唤醒你自己执行 content 里交代的事（会尽力按时执行，若系统限制后台运行，则在用户下次打开应用时补执行）。" +
                "trigger_at 用 yyyy-MM-ddTHH:mm 格式（如 2026-11-23T08:00），必须是未来时间。不支持重复。" +
                "用户说「明天 / 3 天后 / 下周」时，先按【环境】的当前时间换算成明确日期再传 trigger_at，content 里的时间也写明确日期（如「2026-12-08 08:00 取体检报告」）。" +
                "用户说「提醒我……」用 user；用户说「到点你帮我……/你自己记得……」用 self。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "target" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray { +"user"; +"self" }
                    "description" to "通知对象：user 通知用户，self 通知你自己去执行"
                }
                "content" to buildJsonObject {
                    "type" to "string"
                    "description" to "通知内容；target=self 时写清到时候要做什么；时间写明确日期（如 2026-12-08），不要写「明天 / 下周」"
                }
                "trigger_at" to buildJsonObject {
                    "type" to "string"
                    "description" to "触发时间，yyyy-MM-ddTHH:mm，必须是未来时间；相对时间先按当前时间换算成明确日期"
                }
            }
            "required" to buildJsonArray { +"target"; +"content"; +"trigger_at" }
        }

        override suspend fun execute(params: JsonObject): String {
            val target = params.paramString("target") ?: return missingParameter("target")
            if (target != "user" && target != "self") {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "target 必须是 user 或 self",
                    "parameter" to "target",
                    "suggestion" to "通知用户用 user，让自己到点执行用 self"
                )
            }
            val content = params.paramString("content") ?: return missingParameter("content")
            val triggerText = params.paramString("trigger_at") ?: return missingParameter("trigger_at")
            val triggerAt = parseTime(triggerText)
                ?: return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "无法解析 trigger_at「$triggerText」",
                    "parameter" to "trigger_at",
                    "suggestion" to "用 yyyy-MM-ddTHH:mm 格式重试，如 2026-11-23T08:00"
                )
            val now = System.currentTimeMillis()
            if (triggerAt <= now) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "trigger_at 必须是未来时间（当前 ${formatTime(now)}）",
                    "parameter" to "trigger_at",
                    "suggestion" to "与用户确认时间后重新设定"
                )
            }
            val entity = AgentNoticeEntity(
                id = UUID.randomUUID().toString(),
                target = target,
                content = content,
                triggerAt = triggerAt,
                status = "pending",
                result = null,
                createdAt = now,
                updatedAt = now
            )
            dao.insert(entity)
            scheduler.schedule(entity)
            return buildJsonObject {
                "id" to entity.id
                "target" to target
                "content" to content
                "trigger_at" to formatTime(triggerAt)
                "status" to "pending"
                if (target == "self") {
                    "note" to "self 提醒会尽力按时执行；若系统限制后台运行，将在用户下次打开应用时补执行。请如实告知用户这一点，不要承诺一定准时。"
                    if (NoticePermissionHelper.onSelfNoticeCreated(context)) {
                        "permission_hint" to "首次使用 self 提醒：建议提醒用户允许灵记自启动并将电池策略设为无限制，可显著提高按时执行的成功率。"
                    }
                }
            }.toString()
        }
    }

    private class ListNotices(private val dao: AgentNoticeDao) : Tool {
        override val name = "list_notices"
        override val description =
            "列出最近的定时通知（最多 20 条，含 pending 待触发 / running 执行中 / done 已完成 / failed 失败 / cancelled 已取消）。" +
                "用户询问「我设了哪些提醒」或需要取消前先定位时使用。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val notices = dao.getRecentOnce(20)
            return buildJsonObject {
                "count" to notices.size
                "notices" to buildJsonArray {
                    notices.forEach { n ->
                        +buildJsonObject {
                            "id" to n.id
                            "target" to n.target
                            "content" to n.content
                            "trigger_at" to formatTime(n.triggerAt)
                            "status" to n.status
                        }
                    }
                }
            }.toString()
        }
    }

    private class CancelNotice(
        private val dao: AgentNoticeDao,
        private val scheduler: NoticeScheduler
    ) : Tool {
        override val name = "cancel_notice"
        override val description =
            "取消一条尚未触发的定时通知。id 来自 notice 或 list_notices 的返回值；" +
                "正在执行中（running）的 self 通知无法取消。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject {
                    "type" to "string"
                    "description" to "要取消的通知 id"
                }
            }
            "required" to buildJsonArray { +"id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val id = params.paramString("id") ?: return missingParameter("id")
            val notice = dao.getByIdOnce(id) ?: return objectNotFound("定时通知", id)
            if (notice.status != "pending") {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "通知当前状态为 ${notice.status}，只有 pending 的通知可以取消",
                    "suggestion" to "用 list_notices 查看最新状态"
                )
            }
            scheduler.cancel(id)
            dao.updateStatus(id, "cancelled", null, System.currentTimeMillis())
            return buildJsonObject {
                "cancelled" to true
                "id" to id
                "content" to notice.content
            }.toString()
        }
    }
}