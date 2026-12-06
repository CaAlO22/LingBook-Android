package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.lingji.agent.tool.MemoryToolSupport
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.MemoryInsertResult
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.domain.memory.MemoryPolicy
import com.lingji.app.domain.tool.Tool
import com.lingji.app.domain.tool.ToolErrorCode
import com.lingji.app.domain.tool.buildJsonArray
import com.lingji.app.domain.tool.buildJsonObject
import com.lingji.app.domain.tool.missingParameter
import com.lingji.app.domain.tool.objectNotFound
import com.lingji.app.domain.tool.paramInt
import com.lingji.app.domain.tool.paramString
import com.lingji.app.domain.tool.toolError
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 助理长期记忆工具。档案 / 偏好 / 事件三类由 SystemPromptBuilder 按类别常驻注入，
 * fact 不常驻，靠 search_memory 检索；search_memory 同时是取 id 做删除或改写的入口。
 */
object MemoryTools {

    val CATEGORIES = MemoryPolicy.CATEGORIES
    const val PROFILE_CATEGORY = MemoryPolicy.PROFILE

    fun create(dao: AgentMemoryDao): List<Tool> = listOf(
        Remember(dao),
        SearchMemory(dao),
        ForgetMemory(dao)
    )

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

    /**
     * 中文无空格分词，用相邻二字组的重合度做轻量相关性打分。
     * 与 `domain/memory/MemorySimilarity` 用途不同：这里只要召回排序（保留原文二字组，命中越多越靠前），
     * 那边要判「两段话是不是同一件事」，需要剥掉人称与疑问脚手架再归一，故不合并实现。
     */
    private fun bigrams(text: String): Set<String> {
        val clean = text.filter { !it.isWhitespace() }
        if (clean.length < 2) return if (clean.isEmpty()) emptySet() else setOf(clean)
        return (0 until clean.length - 1).map { clean.substring(it, it + 2) }.toSet()
    }

    private class Remember(private val dao: AgentMemoryDao) : Tool {
        override val name = "remember"
        override val description =
            "记录一条关于用户的长期信息。content 写成第三人称短句（如「用户养了一只叫团子的猫」），" +
                "category 可选 profile（称呼/生日等档案信息）/ preference（偏好）/ event（重要事件）/ fact（其他事实），默认 fact。" +
                "preference 只记稳定的个人倾向（口味、作息、沟通风格、审美），不要写入某个具体任务的步骤、入口路径、点击顺序或开关设置——这类内容属于工作流，不要记成偏好。" +
                "只记稳定信息，不记一次性闲聊内容；健康、财务、他人隐私等敏感信息须先征得用户同意再记录。" +
                "非同档案类别有容量上限，超出时最旧条目会被自动淘汰；同类内容尽量合并成一条再记。" +
                "用户说「记住……」或出现明显稳定的信息时主动调用。" +
                "涉及时间时写成明确日期（如「用户 2026-12-08 出差」），不要写「明天」「3 天后」「下周」这类相对说法。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "content" to buildJsonObject {
                    "type" to "string"
                    "description" to "要记住的信息，第三人称短句，一次一条；时间写成明确日期（如 2026-12-08），不要写「明天 / 下周」"
                }
                "category" to buildJsonObject {
                    "type" to "string"
                    "enum" to buildJsonArray {
                        +"profile"; +"preference"; +"event"; +"fact"
                    }
                    "description" to "记忆类别，默认 fact；称呼、生日、长期约定等档案信息用 profile"
                }
            }
            "required" to buildJsonArray { +"content" }
        }

        override suspend fun execute(params: JsonObject): String {
            val content = params.paramString("content") ?: return missingParameter("content")
            val category = params.paramString("category") ?: "fact"
            if (category !in CATEGORIES) {
                return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "category 必须是 ${CATEGORIES.joinToString(" / ")} 之一",
                    "parameter" to "category",
                    "suggestion" to "改用合法的 category 重试"
                )
            }
            val now = System.currentTimeMillis()
            val entity = AgentMemoryEntity(
                id = UUID.randomUUID().toString(),
                content = content,
                category = category,
                createdAt = now,
                updatedAt = now
            )
            // 事务内去重与容量校验：非 profile 类别超限时自动淘汰最旧条目
            val inserted = when (val result = dao.insertWithPolicy(entity, MemoryPolicy.LIMITS)) {
                is MemoryInsertResult.Duplicate -> return duplicateResult(result.existing)
                MemoryInsertResult.ProfileFull -> return toolError(
                    ToolErrorCode.INVALID_PARAMETER,
                    "用户档案已满（${MemoryPolicy.PROFILE_LIMIT} 条），请先合并或更新已有档案条目",
                    "suggestion" to "用 search_memory 找到相关档案条目，forget_memory 删除旧条目后再记录合并后的新条目"
                )
                is MemoryInsertResult.Inserted -> result
            }
            return buildJsonObject {
                "id" to entity.id
                "content" to content
                "category" to category
                "created_at" to formatTime(now)
                if (inserted.evicted.isNotEmpty()) {
                    "evicted" to inserted.evicted.size
                    "note" to "已到类别上限，自动淘汰最旧的 ${inserted.evicted.size} 条记忆"
                }
            }.toString()
        }

        private fun duplicateResult(existing: AgentMemoryEntity): String = buildJsonObject {
            "id" to existing.id
            "content" to existing.content
            "category" to existing.category
            "note" to "这条信息已经记过了，无需重复记录"
        }.toString()
    }

    private class SearchMemory(private val dao: AgentMemoryDao) : Tool {
        override val name = "search_memory"
        override val description =
            "按关键词检索与用户相关的过往记忆，返回按相关度排序的条目及时间。" +
                "档案、偏好、事件已随系统提示词常驻，本工具用来查事实（fact）类条目，也用来定位要改写或删除的条目 id。" +
                "query 用自然语言描述想回忆的事。用户提到「上次/之前/我说过」，" +
                "或话题涉及用户的计划、偏好、人际关系时，先看已注入的记忆，没有再检索；" +
                "没有命中时返回体里会写明「${MemoryToolSupport.SEARCH_EMPTY_HINT}」，" +
                "检索本身失败时写明「${MemoryToolSupport.SEARCH_FAILED_HINT}」——两种情况都照实说明，不要编造。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "query" to buildJsonObject {
                    "type" to "string"
                    "description" to "想回忆的内容，自然语言描述"
                }
                "limit" to buildJsonObject {
                    "type" to "integer"
                    "description" to "最多返回条数，默认 5，最大 20"
                }
            }
            "required" to buildJsonArray { +"query" }
        }

        override suspend fun execute(params: JsonObject): String {
            val query = params.paramString("query") ?: return missingParameter("query")
            val limit = (params.paramInt("limit") ?: 5).coerceIn(1, 20)
            val grams = bigrams(query)
            // 读取失败与「读到了但没有命中」是两回事：都返回空数组会让模型自己补一段回忆，
            // 因此异常走带原因的失败文案，空结果走明确的「未搜索到」提示。
            val memories = try {
                dao.getAllOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return toolError(
                    ToolErrorCode.EXECUTION_FAILED,
                    MemoryToolSupport.searchFailedMessage(e.message),
                    "tool_name" to "search_memory",
                    "suggestion" to "如实告知用户暂时无法确认，不要编造记忆内容；必要时稍后重试"
                )
            }
            val scored = memories.mapNotNull { memory ->
                var score = grams.count { it in memory.content }
                if (query in memory.content) score += 5
                if (score > 0) memory to score else null
            }.sortedWith(compareByDescending<Pair<AgentMemoryEntity, Int>> { it.second }.thenByDescending { it.first.updatedAt })
                .take(limit)
            if (scored.isEmpty()) {
                return buildJsonObject {
                    "results" to buildJsonArray { }
                    "message" to MemoryToolSupport.SEARCH_EMPTY_MESSAGE
                }.toString()
            }
            return buildJsonObject {
                "results" to buildJsonArray {
                    scored.forEach { (memory, _) ->
                        +buildJsonObject {
                            "id" to memory.id
                            "content" to memory.content
                            "category" to memory.category
                            "created_at" to formatTime(memory.createdAt)
                        }
                    }
                }
            }.toString()
        }
    }

    private class ForgetMemory(private val dao: AgentMemoryDao) : Tool {
        override val name = "forget_memory"
        override val description =
            "删除指定记忆。先用 search_memory 定位拿到 id，再调用本工具删除。" +
                "用户要求「忘掉/别记/删掉那条记忆」时必须实际调用并如实反馈结果。"
        override val parameters: JsonObject = buildJsonObject {
            "type" to "object"
            "properties" to buildJsonObject {
                "id" to buildJsonObject {
                    "type" to "string"
                    "description" to "要删除的记忆 id，来自 search_memory 或 remember 的返回值"
                }
            }
            "required" to buildJsonArray { +"id" }
        }

        override suspend fun execute(params: JsonObject): String {
            val id = params.paramString("id") ?: return missingParameter("id")
            val existing = dao.getByIdOnce(id) ?: return objectNotFound("记忆", id)
            dao.deleteById(id)
            return buildJsonObject {
                "deleted" to true
                "id" to id
                "content" to existing.content
            }.toString()
        }
    }
}