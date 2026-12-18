package com.lingji.desktop.ui

import com.google.gson.JsonParser
import com.lingji.core.llm.LLMService
import com.lingji.core.model.NotebookPage
import com.lingji.core.model.PageIndexEntry
import com.lingji.core.model.SearchResult
import com.lingji.core.model.Subject

internal fun Subject.usableIndexes(): Map<String, PageIndexEntry> {
    val cleanIds = pages.orEmpty().filter { it.indexedAt > 0 && it.indexedAt >= it.updatedAt }.map { it.id }.toSet()
    return pageIndexEntries.orEmpty().filter { it.pageId in cleanIds }.associateBy { it.pageId }
}

/** 与 Android IndexService 一样，用关键词、摘要、标题和正文匹配，搜索本身完全离线。 */
internal fun Subject.searchPages(raw: String): List<SearchResult> {
    val indexes = usableIndexes()
    val query = raw.trim().lowercase()
    val terms = query.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
    fun relevance(value: String): Float {
        val text = value.lowercase()
        return terms.count { it in text }.toFloat() / terms.size
    }
    return pages.orEmpty().mapNotNull { page ->
        val entry = indexes[page.id]
        val summary = entry?.summary.orEmpty()
        if (terms.isEmpty()) return@mapNotNull SearchResult(page, 0f, emptyList(), summary)
        val matched = entry?.keywords.orEmpty().filter { term ->
            term.isNotBlank() && terms.any { word ->
                term.contains(word, true) || (term.length > 1 && word.contains(term, true))
            }
        }
        val plain = LLMService.stripDataImages(page.content)
        val score = .4f * (matched.size.toFloat() / entry?.keywords.orEmpty().size.coerceAtLeast(1)) +
            .2f * (relevance(summary) + relevance(page.title) + relevance(plain))
        if (score == 0f) return@mapNotNull null
        val offset = plain.indexOf(terms.first(), ignoreCase = true).coerceAtLeast(0)
        val excerpt = summary.ifBlank { plain.drop((offset - 25).coerceAtLeast(0)).take(145) }
        SearchResult(page, score, matched, excerpt)
    }.sortedByDescending { it.score }
}

internal fun parsePageIndex(page: NotebookPage, output: String): PageIndexEntry {
    val raw = LLMService.sanitizeOutput(output)
    return try {
        val json = JsonParser.parseString(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)).asJsonObject
        val summary = json.get("summary").asString.trim()
        val words = json.getAsJsonArray("keywords").map { it.asString.trim() }.filter(String::isNotBlank).distinct().take(40)
        require(summary.isNotBlank() && words.isNotEmpty())
        PageIndexEntry(page.id, page.title, words, summary.take(1000))
    } catch (_: Exception) { error("模型没有返回有效的摘要和关键词，请重试或手动编辑。") }
}

/** 整理后保留图像原文，模型漏掉的图片按原顺序追加。 */
internal fun restorePictures(original: String, output: String): String {
    val pictures = Regex("""!\[[^\]]*]\(data:image/[^)]+\)""").findAll(original).map { it.value }.toList()
    if (pictures.isEmpty()) return output
    val used = mutableSetOf<Int>()
    val body = Regex("""\[图片(\d+)]""").replace(output) { match ->
        val i = (match.groupValues[1].toIntOrNull() ?: 0) - 1
        if (i in pictures.indices && used.add(i)) "\n\n" + pictures[i] + "\n\n" else match.value
    }
    return (listOf(body.trim()) + pictures.filterIndexed { i, _ -> i !in used }).joinToString("\n\n")
}
