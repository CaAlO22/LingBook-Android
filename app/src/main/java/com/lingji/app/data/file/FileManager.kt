package com.lingji.app.data.file

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.lingji.app.domain.model.Subject
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.TodoRepeat
import com.lingji.app.util.Codec82
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FileManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private companion object {
        const val MAX_IMPORT_CHARS = 8 * 1024 * 1024
    }
    private val gson = Gson()

    private fun java.io.Reader.readLimited(maxChars: Int): String {
        val sb = StringBuilder()
        val buffer = CharArray(8192)
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            if (sb.length + n > maxChars) error("导入文件过大")
            sb.append(buffer, 0, n)
        }
        return sb.toString()
    }

    suspend fun importSubject(uri: Uri): Subject? = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                // 限制导入体积，避免异常文件耗尽内存
                val text = stream.bufferedReader().readLimited(MAX_IMPORT_CHARS)
                importSubjectFromText(text)
            }
        }.getOrNull()
    }

    suspend fun importSubjectFromText(text: String): Subject? = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = text.trim()
            val decoded = Codec82.decode(trimmed)
            val jsonTree = gson.toJsonTree(decoded)
            val parsed = if (jsonTree.isJsonObject) {
                val obj = jsonTree.asJsonObject
                if (!obj.has("type")) {
                    obj.addProperty("type", SubjectType.FRAGMENT.name)
                }
                gson.fromJson(obj, Subject::class.java)
            } else {
                gson.fromJson(jsonTree, Subject::class.java)
            }
            normalizeImportedSubject(parsed)
        }.getOrNull()
    }

    /**
     * 兼容旧版本导出文件：Gson 直接写入字段、不执行 Kotlin 默认参数，
     * 新增字段在旧文件中缺失时会变成 null，这里统一补默认值。
     */
    @Suppress("SENSELESS_COMPARISON")
    private fun normalizeImportedSubject(subject: Subject): Subject = subject.copy(
        todoItems = subject.todoItems ?: emptyList(),
        todoRepeat = subject.todoRepeat ?: TodoRepeat(),
        todoLastResetAt = subject.todoLastResetAt
    )

    suspend fun exportSubject(subject: Subject, uri: Uri) = withContext(Dispatchers.IO) {
        val encoded = encodeSubject(subject)
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法打开输出流")
        stream.use {
            it.write(encoded.toByteArray(Charsets.UTF_8))
        }
    }

    suspend fun encodeSubject(subject: Subject): String = withContext(Dispatchers.IO) {
        Codec82.encodeBase64(subject)
    }

    suspend fun exportPlainJson(subject: Subject, uri: Uri) = withContext(Dispatchers.IO) {
        val json = gson.toJson(subject)
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法打开输出流")
        stream.use {
            it.write(json.toByteArray(Charsets.UTF_8))
        }
    }

    /** 导出纯文本/Markdown（对话记录等）到用户选择的文件。 */
    suspend fun exportText(text: String, uri: Uri) = withContext(Dispatchers.IO) {
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("无法打开输出流")
        stream.use {
            it.write(text.toByteArray(Charsets.UTF_8))
        }
    }
}
