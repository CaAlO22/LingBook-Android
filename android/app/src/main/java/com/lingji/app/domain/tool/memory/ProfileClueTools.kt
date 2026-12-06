package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.MemoryInsertResult
import com.lingji.app.data.db.dao.ProfileClueDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import com.lingji.app.domain.memory.MemoryPolicy
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.objectNotFound
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 档案线索工具。线索是 deep_sleep 每周深读从日记里推断出的「可能是档案的一部分」，
 * 在用户确认之前既不进档案也不进记忆，界面上一直留在「线索」页等处置。
 *
 * 助理只被给到读与处置两种能力，判断权仍归用户：`confirm` 等价于用户在界面上点确认
 * （写入 profile 并把线索标记为 CONFIRMED），`ignore` 只标记 IGNORED、什么都不写。
 * 线索本身不注入系统提示词——未经确认的推断常驻在提示词里，很容易被模型当成已知事实转述。
 */
object ProfileClueTools {

    const val PENDING = "PENDING"
    const val CONFIRMED = "CONFIRMED"
    const val IGNORED = "IGNORED"

    /** 空列表与读库失败分开说，避免模型把「没有线索」补成「有条线索但我看不到」。 */
    const val EMPTY_MESSAGE = "当前没有待确认的档案线索，请勿编造线索内容"

    fun create(clueDao: ProfileClueDao, memoryDao: AgentMemoryDao): List<Tool> = listOf(
        ListProfileClues(clueDao),
        ResolveProfileClue(clueDao, memoryDao)
    )

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(millis))

    /** 证据是日记日期数组；解析不了就当作没有，不把原始 JSON 甩给模型。 */
    private fun evidenceDates(clue: ProfileClueEntity): List<String> = try {
        JsonParser.parseString(clue.evidenceJson).asJsonArray.map { it.asString }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    private class ListProfileClues(private val clueDao: ProfileClueDao) : Tool {
        override val name = "list_profile_clues"
        override val description =
            "列出仍等用户确认的档案线索，返回 id、线索内容与证据日期。" +
                "线索只是从日记里推断出来的可能，不是记忆也不是档案：未经用户确认不得当作事实转述，更不要写进档案。" +
                "用户在对话里明确认可或否决某条线索后，用 resolve_profile_clue 落库；用户问「有什么要我确认的」时也可先看这份清单。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject { }
        }

        override suspend fun execute(params: JsonObject): String {
            val clues = try {
                clueDao.getPending()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    "档案线索读取失败，无法确认是否有待确认线索（原因：${e.message}）",
                    "tool_name" to "list_profile_clues",
                    "suggestion" to "如实告诉用户暂时看不到线索，请他在记忆页里查看；不要编造线索内容"
                )
            }
            if (clues.isEmpty()) {
                return buildJsonObject {
                    "results" to buildJsonArray { }
                    "message" to EMPTY_MESSAGE
                }.toString()
            }
            return buildJsonObject {
                "results" to buildJsonArray {
                    clues.forEach { clue ->
                        +buildJsonObject {
                            "id" to clue.id
                            "content" to clue.content
                            "evidence" to buildJsonArray { evidenceDates(clue).forEach { +it } }
                            "created_at" to formatTime(clue.createdAt)
                        }
                    }
                }
                "note" to "以上线索均未经用户确认，只能作为提问的引子，不能当作已知信息陈述"
            }.toString()
        }
    }

    private class ResolveProfileClue(
        private val clueDao: ProfileClueDao,
        private val memoryDao: AgentMemoryDao
    ) : Tool {
        override val name = "resolve_profile_clue"
        override val description =
            "按用户的答复处置一条档案线索。decision=confirm 把线索内容写进档案（category=profile）并标记 CONFIRMED；" +
                "decision=ignore 只标记 IGNORED，不写入任何内容。" +
                "id 来自 list_profile_clues。只有用户明确说了「对 / 就是这样 / 记下来」或「不对 / 别记」才能调用，" +
                "含糊回应时先问清楚，不要替用户确认。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject {
                    "type" to "string"
                    "description" to "要处置的线索 id，来自 list_profile_clues"
                }
                "decision" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray { +"confirm"; +"ignore" }
                    "description" to "confirm=用户认可，写入档案；ignore=用户否决，只标记忽略"
                }
            }
            "required" to buildJsonArray { +"id"; +"decision" }
        }

        override suspend fun execute(params: JsonObject): String {
            val id = params.paramString("id") ?: return missingParameter("id")
            val decision = params.paramString("decision") ?: return missingParameter("decision")
            if (decision != "confirm" && decision != "ignore") {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "decision 只能是 confirm 或 ignore",
                    "parameter" to "decision",
                    "suggestion" to "按用户的答复改成 confirm / ignore 后重试"
                )
            }
            val clue = try {
                clueDao.getById(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    "档案线索读取失败，无法确认这条线索是否存在（原因：${e.message}）",
                    "tool_name" to "resolve_profile_clue",
                    "suggestion" to "如实告诉用户暂时处置不了，请他在记忆页里操作；不要声称已确认或已忽略"
                )
            } ?: return objectNotFound("档案线索", id)

            if (clue.status != PENDING) {
                return buildJsonObject {
                    "id" to clue.id
                    "content" to clue.content
                    "status" to clue.status
                    "note" to "这条线索此前已处置过，无需重复操作"
                }.toString()
            }

            val now = System.currentTimeMillis()
            if (decision == "ignore") {
                clueDao.updateStatus(clue.id, IGNORED, now)
                return buildJsonObject {
                    "id" to clue.id
                    "content" to clue.content
                    "decision" to "ignore"
                    "status" to IGNORED
                }.toString()
            }

            // 与界面「确认」同一条路径：先写档案，写不进去就不改状态，避免线索显示已确认而档案里没有。
            val memory = AgentMemoryEntity(
                id = UUID.randomUUID().toString(),
                content = clue.content,
                category = MemoryPolicy.PROFILE,
                createdAt = now,
                updatedAt = now
            )
            when (val result = memoryDao.insertWithPolicy(memory, MemoryPolicy.LIMITS)) {
                is MemoryInsertResult.Duplicate -> {
                    clueDao.updateStatus(clue.id, CONFIRMED, now)
                    return buildJsonObject {
                        "id" to clue.id
                        "content" to clue.content
                        "decision" to "confirm"
                        "status" to CONFIRMED
                        "memory_id" to result.existing.id
                        "note" to "档案里已有同样的内容，线索已标记为已确认"
                    }.toString()
                }
                MemoryInsertResult.ProfileFull -> return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "用户档案已满（${MemoryPolicy.PROFILE_LIMIT} 条），请先合并或更新已有档案条目",
                    "suggestion" to "用 search_memory 找到相关档案条目，forget_memory 删除旧条目后再重试确认"
                )
                is MemoryInsertResult.Inserted -> Unit
            }
            clueDao.updateStatus(clue.id, CONFIRMED, now)
            return buildJsonObject {
                "id" to clue.id
                "content" to clue.content
                "decision" to "confirm"
                "status" to CONFIRMED
                "memory_id" to memory.id
            }.toString()
        }
    }
}
