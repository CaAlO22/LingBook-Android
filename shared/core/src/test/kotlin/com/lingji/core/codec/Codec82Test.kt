package com.lingji.core.codec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Codec82Test {

    private data class Note(val id: String, val content: String, val updatedAt: Long)

    @Test
    fun `base82 roundtrip preserves payload`() {
        val note = Note("a-1", "灵记：中文 + emoji 🎉 + \n换行", 1700000000000L)
        val encoded = Codec82.encode(note)
        assertTrue(encoded.startsWith(Codec82.LING82_PREFIX))

        // Gson 以 Any 反序列化时返回 LinkedTreeMap，数字统一为 Double
        val decoded = Codec82.decode(encoded) as Map<*, *>
        assertEquals("a-1", decoded["id"])
        assertEquals("灵记：中文 + emoji 🎉 + \n换行", decoded["content"])
        assertEquals(1700000000000L, (decoded["updatedAt"] as Number).toLong())
    }

    @Test
    fun `base64 variant roundtrip and prefix`() {
        val encoded = Codec82.encodeBase64(mapOf("k" to "值"))
        assertTrue(encoded.startsWith(Codec82.LING64_PREFIX))
        val decoded = Codec82.decode(encoded) as Map<*, *>
        assertEquals("值", decoded["k"])
    }

    @Test
    fun `plain json passes through`() {
        val decoded = Codec82.decode("""{"id":"x"}""") as Map<*, *>
        assertEquals("x", decoded["id"])
    }

    @Test
    fun `malformed input fails loudly`() {
        assertFailsWith<Exception> { Codec82.decode("LING64GZ:not-base64!!!") }
    }
}
