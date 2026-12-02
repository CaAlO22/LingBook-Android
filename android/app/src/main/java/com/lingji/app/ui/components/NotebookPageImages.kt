package com.lingji.app.ui.components

import com.lingji.app.domain.model.NotebookPage

internal val NOTEBOOK_IMAGE_REGEX = "!\\[.*?\\]\\((data:image/[^)]+)\\)".toRegex()

/** 与编辑态解析顺序保持一致，供查看器按 ordinal 重取图片 URI。 */
internal fun notebookPageImageUrls(page: NotebookPage): List<String> =
    NOTEBOOK_IMAGE_REGEX.findAll(page.content)
        .map { it.groupValues[1] }
        .toList()
