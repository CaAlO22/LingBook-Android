package com.lingji.app.data.agent

import com.lingji.agent.prompt.MemoryResidency
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.DiaryDao
import com.lingji.app.data.db.dao.HabitDao
import com.lingji.app.data.db.dao.WorkflowDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.domain.memory.MemoryPolicy
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 提示词记忆上下文的两端口径：端口交出全部类别，常驻与否只由共享层的 MemoryResidency 决定。
 *
 * 安卓端若在读取时就按类别过滤（沿用旧的只取 profile 写法），偏好与事件会静默消失；
 * 共享端若把类别加漏，事实会被永久塞进每条提示词。两边钉在同一张表上才不会漂。
 */
class AndroidPromptContextMemoryTest {

    private val memoryDao = mockk<AgentMemoryDao>()
    private val context by lazy {
        AndroidPromptContext(memoryDao, mockk<DiaryDao>(), mockk<HabitDao>(), mockk<WorkflowDao>(), AndroidPhoneProfile())
    }

    private fun memory(category: String, content: String) =
        AgentMemoryEntity(id = "memory-$category", content = content, category = category, createdAt = 1L, updatedAt = 1L)

    @Test
    fun memories_coversEveryCategoryIncludingFacts() = runTest {
        coEvery { memoryDao.getAllOnce() } returns MemoryPolicy.CATEGORIES.map { memory(it, "条目-$it") }

        val pairs = context.memories()

        assertEquals(MemoryPolicy.CATEGORIES, pairs.map { it.first }.toSet())
        assertEquals("条目-profile", pairs.first { it.first == "profile" }.second)
    }

    @Test
    fun residency_keepsFactsOnDemandAndInjectsTheOtherThree() {
        val resident = MemoryResidency.RESIDENT.map { it.first }.toSet()

        assertEquals(setOf("fact"), MemoryPolicy.CATEGORIES - resident)
        assertFalse("事实不该常驻", resident.contains("fact"))
        assertEquals(3, resident.size)
    }
}
