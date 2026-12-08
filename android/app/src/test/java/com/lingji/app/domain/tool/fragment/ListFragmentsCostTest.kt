package com.lingji.app.domain.tool.fragment

import com.google.gson.JsonObject
import com.lingji.app.data.repository.SubjectRepository
import com.lingji.app.domain.model.Fragment
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单次 `list_fragments` 的真实开销取证：执行耗时与返回体大小。
 *
 * 现场反馈「同一条查询碎片列表连调 7 次、整轮几分钟」，需要先排除工具侧本身很慢这种可能。
 * Room 查询用 mockk 挡掉（那部分是 4 条带索引的 SELECT，另算），这里量的是工具自己
 * 把 N 条碎片全量拼成 JSON 的那一段，也就是每轮都要重新塞进模型上下文的东西。
 */
class ListFragmentsCostTest {

    private val repo = mockk<SubjectRepository>()
    private val tool = FragmentTools.create(repo).first { it.name == "list_fragments" }

    private fun subject(count: Int, contentChars: Int): Subject {
        val body = "碎片".repeat(contentChars / 2)
        val fragments = (0 until count).map { Fragment(id = "f$it", content = "$body$it") }
        return Subject(id = "s1", title = "随手记", type = SubjectType.FRAGMENT, fragments = fragments)
    }

    @Test
    fun `one call is milliseconds even with hundreds of fragments`() = runTest {
        coEvery { repo.getSubjectByIdOnce("s1") } returns subject(count = 400, contentChars = 60)
        val params = JsonObject().apply { addProperty("subject_id", "s1") }

        repeat(3) { tool.execute(params) }
        val samples = (0 until 20).map {
            val t0 = System.nanoTime()
            val result = tool.execute(params)
            val cost = (System.nanoTime() - t0) / 1_000_000L
            it to Pair(cost, result.toByteArray(Charsets.UTF_8).size)
        }
        val costs = samples.map { it.second.first }
        val slowest = costs.max()
        val payload = samples.first().second.second
        println("[tool] payload=${payload} bytes for 400 fragments × 60 chars")
        println("[tool] execute ms: min=${costs.min()} p50=${costs.sorted()[costs.size / 2]} max=$slowest")

        // 7 次同参调用的合计耗时要跟「几分钟」这件事对得上：工具侧不可能吃掉 200 秒。
        val sevenCalls = costs.take(7).sum()
        println("[tool] 7 calls total = ${sevenCalls}ms")
        assertTrue("单次执行应为毫秒级，实测 $slowest ms", slowest < 500L)
        assertTrue("7 次执行合计仍应是毫秒级", sevenCalls < 1_000L)
        // 返回体与碎片条数线性相关，且完全没有分页/时间过滤的余地。
        assertTrue("返回体应远大于模型一轮能舒服吞下的量级", payload > 80_000)
    }

    @Test
    fun `payload scales linearly with fragment count`() = runTest {
        val params = JsonObject().apply { addProperty("subject_id", "s1") }
        val sizes = listOf(100, 200, 400).map { count ->
            coEvery { repo.getSubjectByIdOnce("s1") } returns subject(count = count, contentChars = 60)
            count to tool.execute(params).toByteArray(Charsets.UTF_8).size
        }
        println("[tool] size by count = $sizes")
        for (i in 1 until sizes.size) {
            val ratio = sizes[i].second.toDouble() / sizes[i - 1].second
            assertTrue("条数翻倍时返回体应近似翻倍，实测 $ratio", ratio in 1.8..2.4)
        }
    }
}
