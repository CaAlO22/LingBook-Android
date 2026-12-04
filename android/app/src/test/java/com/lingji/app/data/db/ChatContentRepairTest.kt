package com.lingji.app.data.db

import com.lingji.app.data.db.dao.HomeChatDao
import com.lingji.app.util.ImageDataUri
import com.lingji.app.util.InlineContentBudget
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 信息岛：聊天超大消息修复。
 * 体积策略已与笔记侧合并成一套，这里守住聊天侧原有语义：分块读取绕开 CursorWindow、允许丢图、允许截断正文。
 */
class ChatContentRepairTest {

    private val homeChatDao = mockk<HomeChatDao>(relaxed = true)
    private val repair = ChatContentRepair(homeChatDao)

    private val chunkChars = InlineContentBudget.CHUNK_CHARS

    @Test
    fun oversized_message_is_repaired_with_chat_side_labels_and_drop_allowed() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { homeChatDao.getOversizedMessageIds(any()) } returns listOf("m1")
            coEvery { homeChatDao.getMessageContentLength("m1") } returns 8
            coEvery { homeChatDao.readMessageContentChunk("m1", 1, chunkChars) } returns "很长的消息带图片"
            every {
                ImageDataUri.compactInlineImages(
                    "很长的消息带图片",
                    InlineContentBudget.SAFE_ROW_BYTES,
                    true,
                    true,
                    "[图片已移除以修复会话体积]"
                )
            } returns "修复后的消息"

            val repaired = repair.repairAll()

            val content = slot<String>()
            coVerify(exactly = 1) { homeChatDao.updateMessageContent("m1", capture(content), any()) }
            assertEquals("修复后的消息", content.captured)
            assertEquals(1, repaired)
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun body_is_read_back_in_chunks_so_an_oversized_row_never_crosses_the_cursor_window() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { homeChatDao.getOversizedMessageIds(any()) } returns listOf("m1")
            coEvery { homeChatDao.getMessageContentLength("m1") } returns 300_000
            coEvery { homeChatDao.readMessageContentChunk("m1", 1, chunkChars) } returns "A".repeat(chunkChars)
            coEvery { homeChatDao.readMessageContentChunk("m1", chunkChars + 1, chunkChars) } returns "B".repeat(100_000)
            val read = slot<String>()
            every { ImageDataUri.compactInlineImages(capture(read), any(), any(), any(), any()) } returns "小"

            repair.repairAll()

            assertEquals(300_000, read.captured.length)
            coVerify(exactly = 2) { homeChatDao.readMessageContentChunk("m1", any(), chunkChars) }
        } finally {
            unmockkObject(ImageDataUri)
        }
    }

    @Test
    fun conversation_scoped_repair_touches_only_that_conversation() = runTest {
        mockkObject(ImageDataUri)
        try {
            coEvery { homeChatDao.getOversizedMessageIdsInConversation("c1", any()) } returns listOf("m1")
            coEvery { homeChatDao.getMessageContentLength("m1") } returns 2
            coEvery { homeChatDao.readMessageContentChunk("m1", 1, chunkChars) } returns "内容"
            every { ImageDataUri.compactInlineImages(any(), any(), any(), any(), any()) } returns "内容"

            val repaired = repair.repairConversation("c1")

            assertEquals(0, repaired)
            coVerify(exactly = 0) { homeChatDao.getOversizedMessageIds(any()) }
            coVerify(exactly = 0) { homeChatDao.updateMessageContent(any(), any(), any()) }
        } finally {
            unmockkObject(ImageDataUri)
        }
    }
}
