package com.lingji.syncserver

/** 管理台页面：直接复用 Python 版的 HTML（放在 resources/admin.html，逐字节同源）。 */
object AdminHtml {
    val text: String by lazy {
        AdminHtml::class.java.getResourceAsStream("/admin.html")?.use {
            it.readBytes().toString(Charsets.UTF_8)
        } ?: "<!doctype html><meta charset=\"utf-8\"><h1>admin.html 缺失</h1>"
    }
}
