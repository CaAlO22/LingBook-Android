package com.lingji.app.data.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class McpClientResponseLimitTest {

    @Test
    fun `reads UTF-8 response within both limits across chunk boundaries`() {
        val text = "data: {\"result\":{\"text\":\"灵记\"}}\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val input = object : InputStream() {
            private val delegate = ByteArrayInputStream(bytes)

            override fun read(): Int = delegate.read()

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                delegate.read(b, off, minOf(len, 1))
        }

        val actual = readResponseTextLimited(
            input = input,
            maxBytes = bytes.size.toLong(),
            maxChars = text.length
        )

        assertEquals(text, actual)
    }

    @Test
    fun `rejects response exceeding byte limit while reading`() {
        val input = ByteArrayInputStream(ByteArray(1024) { 'x'.code.toByte() })

        val error = assertThrows(IOException::class.java) {
            readResponseTextLimited(input, maxBytes = 8, maxChars = 1024)
        }

        assertTrue(error.message.orEmpty().contains("字节"))
    }

    @Test
    fun `rejects response exceeding character limit`() {
        val input = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))

        val error = assertThrows(IOException::class.java) {
            readResponseTextLimited(input, maxBytes = 5, maxChars = 4)
        }

        assertTrue(error.message.orEmpty().contains("字符"))
    }
}
