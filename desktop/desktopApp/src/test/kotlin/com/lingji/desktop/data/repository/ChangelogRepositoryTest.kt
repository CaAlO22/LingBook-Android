package com.lingji.desktop.data.repository

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChangelogRepositoryTest {
    @Test
    fun `built in Android release history is available offline`() {
        val entries = ChangelogRepository.load()
        assertTrue(entries.isNotEmpty())
        assertTrue(entries.all { it.version.isNotBlank() && it.sections.isNotEmpty() })
    }

    @Test
    fun `empty and malformed entries are omitted without reordering valid history`() {
        val text = """[null,{}, {"version":"bad","sections":[]},
            {"version":"2","date":"2026-12-03","sections":[null,{"title":"fix","items":["one",null,"",{}]}]},
            {"version":"1","sections":[{"items":["two"]}]}]"""
        val entries = ChangelogRepository.parse(text)
        assertEquals(listOf("2", "1"), entries.map { it.version })
        assertEquals(listOf("one"), entries.first().sections.single().items)
        assertTrue(ChangelogRepository.parse("{}").isEmpty())
    }
}
