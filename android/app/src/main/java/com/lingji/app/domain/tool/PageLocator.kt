package com.lingji.app.domain.tool

import com.google.gson.JsonObject
import com.lingji.agent.tool.PageLocatorSupport
import com.lingji.agent.tool.PageLookupResult
import com.lingji.agent.tool.PageRef
import com.lingji.app.domain.model.NotebookPage
import com.lingji.app.domain.model.Subject

/**
 * 页面的人类可读定位。id 是 36 位 UUID，LLM 逐 token 复现容易出错；
 * page_index（整数）和 page_title（自然语言）作为可选精确匹配入口。
 */
sealed interface PageLookup {
    data class Ok(val page: NotebookPage, val index: Int) : PageLookup
    data class Fail(val error: String) : PageLookup
}

/**
 * 按 page_id > page_index > page_title 的优先级定位；标题歧义时返回候选。
 *
 * 定位规则与错误文案在共享层 [PageLocatorSupport]（桌面端 get_page 走同一段代码），
 * 这里只负责把 Room 领域模型换成 [PageRef]、再把命中的序号换回真实的 [NotebookPage]。
 */
fun locatePage(subject: Subject, params: JsonObject): PageLookup {
    val pages = subject.pages ?: emptyList()
    val refs = pages.map { PageRef(it.id, it.title, it.content, it.updatedAt) }
    return when (val result = PageLocatorSupport.locate(refs, params, subject.id)) {
        is PageLookupResult.Fail -> PageLookup.Fail(result.error)
        is PageLookupResult.Ok -> PageLookup.Ok(pages[result.index], result.index)
    }
}
