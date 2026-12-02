package com.lingji.agent.llm

import com.google.gson.Gson

/** 模型最终回答的清洗：与安卓 LLMService.sanitizeOutput 逐字一致，跨端统一。 */
object Sanitize {

    private val gson = Gson()

    fun output(text: String): String {
        if (text.isBlank()) return ""
        try {
            @Suppress("UNCHECKED_CAST")
            val obj = gson.fromJson(text, Map::class.java) as? Map<String, Any?> ?: emptyMap()
            listOf("final_answer", "final", "answer", "output", "output_text", "response", "content", "text").forEach { key ->
                val value = obj[key]
                if (value is String) return value.trim()
            }
        } catch (_: Exception) {
        }
        val cleaned = text.trim()
        listOf(
            Regex("<final_answer>(.*?)</final_answer>", RegexOption.DOT_MATCHES_ALL),
            Regex("<final>(.*?)</final>", RegexOption.DOT_MATCHES_ALL),
            Regex("<answer>(.*?)</answer>", RegexOption.DOT_MATCHES_ALL),
            Regex("<output>(.*?)</output>", RegexOption.DOT_MATCHES_ALL)
        ).forEach { re ->
            re.find(cleaned)?.let { return it.groupValues[1].replace(Regex("</?[^>]+>"), "").trim() }
        }
        // 只认「行首 + 冒号」的答案前缀形式：正文里随手出现的 answer / output 字样
        // 不再被当作截断点，避免把前面的正文连同 HTML 块一起吞掉。
        val prefixOptions = setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        listOf(
            Regex("^[ \\t]*(?:最终答案|答案)[ \\t]*[:：][ \\t]*([\\s\\S]*)", prefixOptions),
            Regex("^[ \\t]*Final[ \\t]*Answer[ \\t]*[:：][ \\t]*([\\s\\S]*)", prefixOptions),
            Regex("^[ \\t]*Answer[ \\t]*[:：][ \\t]*([\\s\\S]*)", prefixOptions),
            Regex("^[ \\t]*Output[ \\t]*[:：][ \\t]*([\\s\\S]*)", prefixOptions)
        ).forEach { re ->
            re.find(cleaned)?.groupValues?.get(1)?.let { return it.trim() }
        }
        val header = Regex("^#\\s+.+$", RegexOption.MULTILINE).find(cleaned)
        if (header != null) {
            val h = header.value
            val first = cleaned.indexOf(h)
            val second = cleaned.indexOf(h, first + h.length)
            if (second > first) {
                val a = cleaned.substring(first, second).trim()
                val b = cleaned.substring(second).trim()
                if (a == b) return a
            }
        }
        if (cleaned.length % 2 == 0) {
            val half = cleaned.substring(0, cleaned.length / 2).trim()
            val other = cleaned.substring(cleaned.length / 2).trim()
            if (half == other) return half
        }
        return stripFence(cleaned)
    }

    /**
     * 只在「整段回答被一层围栏包住」时拆掉围栏（部分模型会把整段答案塞进代码块）。
     * ```html / ```svg 一律原样保留，交给消息分段解析成内联图示。
     */
    private fun stripFence(input: String): String {
        val out = input.trim()
        val opener = Regex(
            "^[ \\t]*(`{3,}|~{3,})[ \\t]*([A-Za-z0-9_+.-]*)[ \\t]*$",
            RegexOption.MULTILINE
        ).find(out) ?: return out
        // 围栏前还有正文 → 这是正文里夹的代码块/图示块，不能当整段包裹处理。
        if (out.substring(0, opener.range.first).isNotBlank()) return out
        val lang = opener.groupValues[2].lowercase()
        if (lang == "html" || lang == "svg") return out
        val mark = opener.groupValues[1]
        val closer = Regex(
            "^[ \\t]*${Regex.escape(mark.take(1))}{${mark.length},}[ \\t]*$",
            RegexOption.MULTILINE
        ).findAll(out).lastOrNull() ?: return out
        if (closer.range.first <= opener.range.last) return out
        // 围栏后还有正文 → 同理，保持原样。
        if (out.substring(closer.range.last + 1).isNotBlank()) return out
        return out.substring(opener.range.last + 1, closer.range.first).trim()
    }
}
