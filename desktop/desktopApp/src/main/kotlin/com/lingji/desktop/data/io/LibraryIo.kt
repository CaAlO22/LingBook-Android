package com.lingji.desktop.data.io

import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.desktop.data.repository.LibrarySnapshot
import com.google.gson.GsonBuilder
import com.google.gson.JsonSyntaxException
import java.io.File

/**
 * 导入导出：整库 JSON（桌面自有格式 v1，字段与 core 模型一致）与单篇 Markdown。
 * `.ling`（LING82GZ）互通留给同步/迁移阶段，此处不混入。
 */
object LibraryIo {

    private val gson = GsonBuilder().setPrettyPrinting().create()

    private const val APP = "lingji-desktop"
    private const val VERSION = 1

    data class LibraryBundle(
        val app: String = APP,
        val version: Int = VERSION,
        val exportedAt: Long = System.currentTimeMillis(),
        val folders: List<com.lingji.core.model.Folder> = emptyList(),
        val subjects: List<Subject> = emptyList(),
    )

    fun writeJson(file: File, snapshot: LibrarySnapshot): File {
        file.parentFile?.mkdirs()
        val bundle = LibraryBundle(folders = snapshot.folders, subjects = snapshot.subjects)
        file.writeText(gson.toJson(bundle), Charsets.UTF_8)
        return file
    }

    fun readJson(file: File): LibrarySnapshot {
        val text = file.readText(Charsets.UTF_8)
        val bundle = try {
            gson.fromJson(text, LibraryBundle::class.java)
        } catch (e: JsonSyntaxException) {
            throw IllegalArgumentException("不是有效的灵记 JSON：${e.message}")
        }
        require(bundle != null) { "JSON 内容为空" }
        require(bundle.app == APP) { "不是灵记桌面端导出的 JSON（app=${bundle.app}）" }
        require(bundle.version <= VERSION) { "JSON 版本过新（${bundle.version} > $VERSION）" }
        val folders = bundle.folders ?: emptyList()
        val subjects = (bundle.subjects ?: emptyList()).map { subject ->
            when (subject.type) {
                SubjectType.NOTEBOOK -> subject.copy(pages = subject.pages ?: emptyList())
                SubjectType.FRAGMENT -> subject.copy(
                    fragments = subject.fragments ?: emptyList(),
                    unmergedFragments = subject.unmergedFragments ?: emptyList(),
                )
                SubjectType.TODO -> subject.copy(todoItems = subject.todoItems ?: emptyList())
            }
        }
        return LibrarySnapshot(folders, subjects)
    }

    /** 笔记导出为 Markdown：笔记本按页拼接，片段/待办按语义化文本输出。 */
    fun noteMarkdown(subject: Subject): String = buildString {
        append("# ").append(subject.title.ifBlank { "未命名" }).append("\n\n")
        when (subject.type) {
            SubjectType.NOTEBOOK -> subject.pages.orEmpty().forEachIndexed { index, page ->
                if (page.title.isNotBlank()) append("## ").append(page.title).append("\n\n")
                val content = page.content.trimEnd()
                if (content.isNotEmpty()) {
                    append(content)
                    if (!content.endsWith("\n")) append("\n")
                }
                if (index != subject.pages.orEmpty().lastIndex) append("\n")
            }
            SubjectType.FRAGMENT -> {
                val body = subject.aggregatedNote.ifBlank {
                    subject.fragments.joinToString("\n\n") { "- ${it.content}" }
                }
                append(body.trimEnd()).append("\n")
            }
            SubjectType.TODO -> subject.todoItems.forEach { item ->
                append(if (item.isDone) "- [x] " else "- [ ] ").append(item.content).append("\n")
            }
        }
    }

    fun writeNoteMarkdown(file: File, subject: Subject): File {
        file.writeText(noteMarkdown(subject), Charsets.UTF_8)
        return file
    }

    /** 导出全部笔记到目录，返回写出的文件数。 */
    fun writeAllMarkdown(dir: File, snapshot: LibrarySnapshot): Int {
        dir.mkdirs()
        val used = mutableSetOf<String>()
        var count = 0
        snapshot.subjects.forEach { subject ->
            val base = safeFileName(subject.title.ifBlank { "未命名" })
            var name = "$base.md"
            var index = 2
            while (name in used) {
                name = "$base-$index.md"
                index++
            }
            used += name
            File(dir, name).writeText(noteMarkdown(subject), Charsets.UTF_8)
            count++
        }
        return count
    }

    /** 把 Markdown 文件导入为一篇单页笔记本（标题取文件名）。 */
    fun markdownAsSubject(file: File, folderId: String?): Subject {
        val title = file.nameWithoutExtension.ifBlank { "导入的笔记" }
        val page = NotebookPage(title = "", content = file.readText(Charsets.UTF_8))
        return Subject.create(title, SubjectType.NOTEBOOK).copy(
            folderId = folderId,
            pages = listOf(page),
            aggregatedNote = "",
        )
    }

    fun safeFileName(raw: String): String =
        raw.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "未命名" }.take(80)
}
