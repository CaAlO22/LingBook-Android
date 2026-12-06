package com.lingji.app.domain.tool.memory

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lingji.app.data.db.dao.AgentMemoryDao
import com.lingji.app.data.db.dao.MemoryInsertResult
import com.lingji.app.data.db.dao.ProfileClueDao
import com.lingji.app.data.db.entities.AgentMemoryEntity
import com.lingji.app.data.db.entities.ProfileClueEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 档案线索工具的处置口径。
 *
 * 线索是深读推断出来的、还没经用户确认的内容，工具只能读与按用户答复处置：
 * confirm 必须与界面「确认」走同一条落库路径（写档案 + 标记 CONFIRMED），
 * 且档案写不进去时绝不能先把线索标成已确认——否则线索页显示已确认、档案里却没有，用户两头对不上。
 */
class ProfileClueToolsTest {

    private val clueDao = mockk<ProfileClueDao>()
    private val memoryDao = mockk<AgentMemoryDao>()
    private val tools by lazy { ProfileClueTools.create(clueDao, memoryDao).associateBy { it.name } }

    private fun clue(
        status: String = ProfileClueTools.PENDING,
        content: String = "用户最近在学 Rust"
    ) = ProfileClueEntity(
        id = "clue-1",
        content = content,
        evidenceJson = "[\"2026-11-28\",\"2026-11-29\"]",
        status = status,
        createdAt = 1L,
        updatedAt = 1L
    )

    private suspend fun resolve(id: String?, decision: String?): String = tools.getValue("resolve_profile_clue").execute(
        JsonObject().apply {
            id?.let { addProperty("id", it) }
            decision?.let { addProperty("decision", it) }
        }
    )

    @Test
    fun list_returnsPendingCluesWithIdsAndEvidence() = runTest {
        coEvery { clueDao.getPending() } returns listOf(clue())

        val result = JsonParser.parseString(tools.getValue("list_profile_clues").execute(JsonObject())).asJsonObject
        val first = result.getAsJsonArray("results")[0].asJsonObject

        assertEquals("clue-1", first.get("id").asString)
        assertEquals("用户最近在学 Rust", first.get("content").asString)
        assertEquals(2, first.getAsJsonArray("evidence").size())
        assertTrue(result.get("note").asString.contains("未经用户确认"))
    }

    @Test
    fun list_whenNothingPending_saysSoInsteadOfLeavingItBlank() = runTest {
        coEvery { clueDao.getPending() } returns emptyList()

        val result = JsonParser.parseString(tools.getValue("list_profile_clues").execute(JsonObject())).asJsonObject

        assertTrue(result.getAsJsonArray("results").isEmpty())
        assertEquals(ProfileClueTools.EMPTY_MESSAGE, result.get("message").asString)
    }

    @Test
    fun confirm_writesProfileMemoryThenMarksClueConfirmed() = runTest {
        val inserted = slot<AgentMemoryEntity>()
        coEvery { clueDao.getById("clue-1") } returns clue()
        coEvery { memoryDao.insertWithPolicy(capture(inserted), any()) } returns MemoryInsertResult.Inserted(emptyList())
        coEvery { clueDao.updateStatus(any(), any(), any()) } returns 1

        val result = JsonParser.parseString(resolve("clue-1", "confirm")).asJsonObject

        assertEquals("profile", inserted.captured.category)
        assertEquals("用户最近在学 Rust", inserted.captured.content)
        assertEquals(ProfileClueTools.CONFIRMED, result.get("status").asString)
        assertEquals(inserted.captured.id, result.get("memory_id").asString)
        coVerify { clueDao.updateStatus("clue-1", ProfileClueTools.CONFIRMED, any()) }
    }

    @Test
    fun confirm_withFullProfile_reportsErrorAndKeepsCluePending() = runTest {
        coEvery { clueDao.getById("clue-1") } returns clue()
        coEvery { memoryDao.insertWithPolicy(any(), any()) } returns MemoryInsertResult.ProfileFull

        val result = resolve("clue-1", "confirm")

        assertTrue(result.startsWith("Error: "))
        assertTrue(result.contains("档案已满"))
        coVerify(exactly = 0) { clueDao.updateStatus(any(), any(), any()) }
    }

    @Test
    fun confirm_whenSameContentAlreadyInProfile_stillClosesTheClue() = runTest {
        coEvery { clueDao.getById("clue-1") } returns clue()
        coEvery { memoryDao.insertWithPolicy(any(), any()) } returns
            MemoryInsertResult.Duplicate(AgentMemoryEntity("memory-9", "用户最近在学 Rust", "profile", 1L, 1L))
        coEvery { clueDao.updateStatus(any(), any(), any()) } returns 1

        val result = JsonParser.parseString(resolve("clue-1", "confirm")).asJsonObject

        assertEquals("memory-9", result.get("memory_id").asString)
        assertEquals(ProfileClueTools.CONFIRMED, result.get("status").asString)
        assertTrue(result.get("note").asString.contains("已有同样的内容"))
    }

    @Test
    fun ignore_marksIgnoredWithoutWritingAnything() = runTest {
        coEvery { clueDao.getById("clue-1") } returns clue()
        coEvery { clueDao.updateStatus(any(), any(), any()) } returns 1

        val result = JsonParser.parseString(resolve("clue-1", "ignore")).asJsonObject

        assertEquals(ProfileClueTools.IGNORED, result.get("status").asString)
        assertFalse("否决的线索不得写进记忆", result.has("memory_id"))
        coVerify(exactly = 0) { memoryDao.insertWithPolicy(any(), any()) }
    }

    @Test
    fun alreadyResolvedClue_isReportedWithoutSecondWrite() = runTest {
        coEvery { clueDao.getById("clue-1") } returns clue(status = ProfileClueTools.IGNORED)

        val result = JsonParser.parseString(resolve("clue-1", "confirm")).asJsonObject

        assertEquals(ProfileClueTools.IGNORED, result.get("status").asString)
        coVerify(exactly = 0) { memoryDao.insertWithPolicy(any(), any()) }
        coVerify(exactly = 0) { clueDao.updateStatus(any(), any(), any()) }
    }

    @Test
    fun missingParametersAndUnknownId_areReportedAsErrors() = runTest {
        coEvery { clueDao.getById("nope") } returns null

        assertTrue(resolve(null, "confirm").startsWith("Error: "))
        assertTrue(resolve("clue-1", null).startsWith("Error: "))
        assertTrue(resolve("nope", "confirm").contains("OBJECT_NOT_FOUND"))
        assertTrue(resolve("clue-1", "maybe").contains("INVALID_PARAMETER"))
    }

    @Test
    fun descriptions_forbidTreatingCluesAsConfirmedInformation() {
        assertTrue(tools.getValue("list_profile_clues").description.contains("未经用户确认"))
        assertTrue(tools.getValue("resolve_profile_clue").description.contains("明确"))
    }
}
