package com.lingji.app.data.remote

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 收尾清洗不能破坏正文里夹着的围栏块：旧实现会把首行正文连同闭合围栏一起裁掉，
 * 残留下来的半截 ```html 在对话流里就成了永远转圈的占位块。
 */
class LLMServiceSanitizeTest {

    @Test
    fun proseBeforeHtmlFence_isKeptIntact() {
        val content = "这是图示效果：\n\n```html\n<div>x</div>\n```"
        assertEquals(content, LLMService.sanitizeOutput(content))
    }

    @Test
    fun proseAfterHtmlFence_isKeptIntact() {
        val content = "前文\n```html\n<div>x</div>\n```\n后文"
        assertEquals(content, LLMService.sanitizeOutput(content))
    }

    @Test
    fun htmlFenceOnly_isKeptForInlineRenderer() {
        val content = "```html\n<div>x</div>\n```"
        assertEquals(content, LLMService.sanitizeOutput(content))
    }

    @Test
    fun wholeAnswerWrappedInMarkdownFence_isUnwrapped() {
        val content = "```markdown\n# 标题\n正文\n```"
        assertEquals("# 标题\n正文", LLMService.sanitizeOutput(content))
    }

    @Test
    fun answerWordInProse_isNotTreatedAsAnswerPrefix() {
        val content = "这道题的 answer 是 42，下面是图示：\n\n```html\n<div>x</div>\n```"
        assertEquals(content, LLMService.sanitizeOutput(content))
    }

    @Test
    fun plainText_isUnchanged() {
        val content = "普通的一段回答，没有任何代码块。"
        assertEquals(content, LLMService.sanitizeOutput(content))
    }
}
