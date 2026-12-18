package com.lingji.desktop.data.io

import com.lingji.core.model.NotebookPage
import com.lingji.core.model.Subject
import com.lingji.core.model.SubjectType
import com.lingji.desktop.data.repository.LibrarySnapshot
import com.lingji.core.codec.Codec82
import com.lingji.core.model.generateId
import com.lingji.core.model.TodoRepeat
import com.google.gson.JsonParser
import com.google.gson.GsonBuilder
import com.google.gson.JsonSyntaxException
import java.io.File

/**
 * 导入导出：整库 JSON（桌面自有格式 v1，字段与 core 模型一致）与单篇 Markdown。
 * 与 Android 一致，单篇使用 LING64GZ，兼容 LING82GZ 和纯 JSON。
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

    fun writeLing(file: File, subject: Subject) {
        val text = Codec82.encodeBase64(subject)
        require(text.length <= 8 * 1024 * 1024) { "超过手机端单篇导入上限，请拆分笔记" }
        file.writeText(text)
    }

    /** 导入为独立副本，重建父子引用，避免旧备份覆盖正在使用的笔记。 */
    fun readImport(file: File, folderId: String?): LibrarySnapshot {
        if (file.extension.equals("md", true)) return LibrarySnapshot(subjects = listOf(markdownAsSubject(file, folderId)))
        val tree = if (file.extension.equals("ling", true)) {
            require(file.length() <= 16L * 1024 * 1024) { "文件过大" }
            gson.toJsonTree(Codec82.decode(file.readText()))
        } else file.reader().use { JsonParser.parseReader(it) }
        require(tree.isJsonObject) { "无法识别的文件" }
        val obj = tree.asJsonObject
        val snapshot = if (obj.has("subjects")) {
            require(obj["app"]?.asString == APP) { "不是灵记笔记库" }
            readJson(file)
        } else {
            require(obj.has("title") && (obj.has("type") || obj.has("fragments") || obj.has("aggregatedNote"))) { "不是灵记笔记" }
            obj.addProperty("type", obj["type"]?.asString?.uppercase() ?: "FRAGMENT")
            val raw = gson.fromJson(obj, Subject::class.java)
            @Suppress("USELESS_ELVIS")
            val normalized = raw.copy(id = generateId(), fragments = raw.fragments ?: emptyList(),
                unmergedFragments = raw.unmergedFragments ?: emptyList(), aggregatedNote = raw.aggregatedNote ?: "",
                studyPlan = raw.studyPlan ?: "", todoItems = raw.todoItems ?: emptyList(), todoRepeat = raw.todoRepeat ?: TodoRepeat())
            LibrarySnapshot(subjects = listOf(normalized))
        }
        val folders = snapshot.folders.associate { it.id to generateId() }
        return LibrarySnapshot(snapshot.folders.map { it.copy(id = folders.getValue(it.id), parentId = folders[it.parentId] ?: folderId) },
            snapshot.subjects.map { note ->
                val pages = note.pages?.map { it.copy(id = generateId()) }
                val pageIds = note.pages.orEmpty().zip(pages.orEmpty()).associate { (old, new) -> old.id to new.id }
                val index = note.pages.orEmpty().indexOfFirst { it.id == note.lastOpenedPageId }
                note.copy(id = generateId(), folderId = folders[note.folderId] ?: folderId,
                    pages = if (note.type == SubjectType.NOTEBOOK && pages.isNullOrEmpty()) listOf(NotebookPage()) else pages,
                    lastOpenedPageId = pages?.getOrNull(index)?.id, pageIndex = null,
                    pageIndexEntries = note.pageIndexEntries?.mapNotNull { entry ->
                        pageIds[entry.pageId]?.let { entry.copy(pageId = it) }
                    },
                    fragments = note.fragments.map { it.copy(id = generateId(), isMerged = true) },
                    unmergedFragments = note.unmergedFragments.map { it.copy(id = generateId(), isMerged = false) },
                    todoItems = note.todoItems.map { it.copy(id = generateId()) })
            })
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
                if (subject.studyPlan.isNotBlank()) append("\n## 学习计划\n\n").append(subject.studyPlan).append("\n")
                if (subject.unmergedFragments.isNotEmpty()) {
                    append("\n## 待整理碎片\n\n")
                    subject.unmergedFragments.forEach { append("- ").append(it.content).append("\n") }
                }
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
            while (name in used || File(dir, name).exists()) {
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
