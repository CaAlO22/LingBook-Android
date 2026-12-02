package com.lingji.app.data.file

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import com.lingji.app.R
import com.lingji.app.data.db.LingjiDatabase
import com.lingji.app.data.db.entities.NotebookPageEntity
import com.lingji.app.data.db.entities.SubjectEntity
import com.lingji.app.data.pdf.PdfImportSupport
import com.lingji.app.data.pdf.PdfPageRenderer
import com.lingji.app.domain.model.SubjectType
import com.lingji.app.domain.model.generateId
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class PdfImportFailure {
    UNREADABLE,
    INVALID,
    EMPTY,
    RENDER_FAILED,
    SAVE_FAILED
}

sealed interface PdfImportResult {
    data class Success(val subjectId: String, val pageCount: Int) : PdfImportResult
    data class Failure(val reason: PdfImportFailure, val message: String) : PdfImportResult
}

/**
 * PDF 笔记本导入器。
 *
 * 先将所有页面逐页渲染为缓存 JPEG，再在单个 Room 事务中逐页读取并写入，
 * 避免把整本 PDF 的 Bitmap/Base64 同时留在内存中。
 */
@Singleton
class PdfNotebookImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: LingjiDatabase
) {
    suspend fun import(uri: Uri): PdfImportResult = withContext(Dispatchers.IO) {
        val tempDir = File(context.cacheDir, "pdf_import_${UUID.randomUUID()}")
        var tempDirCreated = false
        try {
            if (!tempDir.mkdirs()) return@withContext failure(PdfImportFailure.SAVE_FAILED)
            tempDirCreated = true
            importBlocking(uri, tempDir)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // 信息岛：大页面渲染/编码可能抛出 OutOfMemoryError 等 Error，
            // 这里统一转成失败结果，避免导入 PDF 时直接闪退。
            failure(PdfImportFailure.INVALID)
        } finally {
            if (tempDirCreated) tempDir.deleteRecursively()
        }
    }

    private suspend fun importBlocking(uri: Uri, tempDir: File): PdfImportResult {
        val descriptor = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        } ?: return failure(PdfImportFailure.UNREADABLE)

        return descriptor.use { parcelFileDescriptor ->
            val renderer = try {
                PdfRenderer(parcelFileDescriptor)
            } catch (_: Exception) {
                return failure(PdfImportFailure.INVALID)
            }
            try {
                val pageCount = renderer.pageCount
                if (pageCount <= 0) return failure(PdfImportFailure.EMPTY)

                val renderedPageCount = try {
                    renderPagesToCache(renderer, tempDir)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    return failure(PdfImportFailure.RENDER_FAILED)
                }
                if (renderedPageCount != pageCount) {
                    return failure(PdfImportFailure.RENDER_FAILED)
                }

                val displayName = queryDisplayName(uri) ?: uri.lastPathSegment
                val title = PdfImportSupport.titleFromFileName(
                    displayName,
                    context.getString(R.string.pdf_import_default_title)
                )
                val now = System.currentTimeMillis()
                val subjectId = generateId()
                val orderIndex = try {
                    nextOrderIndex()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    return failure(PdfImportFailure.SAVE_FAILED)
                }
                val subject = SubjectEntity(
                    id = subjectId,
                    title = title,
                    type = SubjectType.NOTEBOOK.name.lowercase(),
                    aggregatedNote = "",
                    prevAggregatedNote = null,
                    studyPlan = "",
                    createdAt = now,
                    orderIndex = orderIndex,
                    pageIndexJson = "[]",
                    lastOpenedPageId = null,
                    folderId = null,
                    updatedAt = now
                )

                try {
                    database.withTransaction {
                        val subjectDao = database.subjectDao()
                        val pageDao = database.notebookPageDao()
                        subjectDao.insert(subject)
                        for (index in 0 until pageCount) {
                            val pageFile = File(tempDir, PdfImportSupport.pageFileName(index))
                            val jpegBytes = pageFile.readBytes()
                            if (jpegBytes.isEmpty()) error("PDF 页面缓存为空")
                            val pageNumber = index + 1
                            val pageTitle = PdfImportSupport.pageTitle(
                                pageNumber,
                                context.getString(R.string.pdf_import_page_title)
                            )
                            val content = PdfImportSupport.jpegMarkdown(
                                context.getString(R.string.pdf_import_image_alt),
                                jpegBytes
                            )
                            pageDao.insert(
                                NotebookPageEntity(
                                    id = generateId(),
                                    subjectId = subjectId,
                                    title = pageTitle,
                                    content = content,
                                    orderIndex = index,
                                    createdAt = now,
                                    updatedAt = now,
                                    indexedAt = 0
                                )
                            )
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    return failure(PdfImportFailure.SAVE_FAILED)
                }

                PdfImportResult.Success(subjectId = subjectId, pageCount = pageCount)
            } finally {
                runCatching { renderer.close() }
            }
        }
    }

    private fun renderPagesToCache(renderer: PdfRenderer, tempDir: File): Int {
        for (index in 0 until renderer.pageCount) {
            val page = renderer.openPage(index)
            try {
                val bitmap = PdfPageRenderer.render(page)
                try {
                    val pageFile = File(tempDir, PdfImportSupport.pageFileName(index))
                    val jpegBytes = encodeJpegWithinLimit(
                        bitmap,
                        context.getString(R.string.pdf_import_image_alt)
                    )
                    pageFile.writeBytes(jpegBytes)
                } finally {
                    bitmap.recycle()
                }
            } finally {
                page.close()
            }
        }
        return renderer.pageCount
    }

    /** 保持 JPEG 质量不变，仅在单页 Base64 超过笔记页上限时缩小该页。 */
    private fun encodeJpegWithinLimit(bitmap: Bitmap, altText: String): ByteArray {
        var candidate = bitmap
        try {
            while (true) {
                val output = ByteArrayOutputStream()
                val compressed = candidate.compress(
                    Bitmap.CompressFormat.JPEG,
                    PdfImportSupport.JPEG_QUALITY,
                    output
                )
                if (!compressed) error("PDF 页面 JPEG 编码失败")
                val bytes = output.toByteArray()
                if (PdfImportSupport.jpegMarkdownLength(
                        altText,
                        bytes.size
                    ) <= PdfImportSupport.MAX_IMPORTED_PAGE_CONTENT_CHARS
                ) {
                    return bytes
                }

                val nextWidth = (candidate.width * 0.85f).toInt().coerceAtLeast(1)
                val nextHeight = (candidate.height * 0.85f).toInt().coerceAtLeast(1)
                if (nextWidth == candidate.width && nextHeight == candidate.height) {
                    error("PDF 页面内容超过笔记页上限")
                }
                val scaled = Bitmap.createScaledBitmap(candidate, nextWidth, nextHeight, true)
                if (candidate !== bitmap) candidate.recycle()
                candidate = scaled
            }
        } finally {
            if (candidate !== bitmap) candidate.recycle()
        }
    }

    private suspend fun nextOrderIndex(): Int {
        val subjects = database.subjectDao().getAllOnce()
        val folders = database.folderDao().getAllOnce()
        return maxOf(
            subjects.maxOfOrNull { it.orderIndex } ?: -1,
            folders.maxOfOrNull { it.orderIndex } ?: -1
        ) + 1
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun failure(reason: PdfImportFailure): PdfImportResult.Failure {
        val messageRes = when (reason) {
            PdfImportFailure.UNREADABLE -> R.string.pdf_import_unreadable
            PdfImportFailure.INVALID -> R.string.pdf_import_invalid
            PdfImportFailure.EMPTY -> R.string.pdf_import_empty
            PdfImportFailure.RENDER_FAILED -> R.string.pdf_import_render_failed
            PdfImportFailure.SAVE_FAILED -> R.string.pdf_import_save_failed
        }
        return PdfImportResult.Failure(reason, context.getString(messageRes))
    }
}
