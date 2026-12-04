package com.lingji.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * 信息岛：内联图片编码。
 *
 * 聊天和笔记都把图片以 base64 data URI 直接写进 SQLite 文本字段。SQLite 的
 * CursorWindow 单行上限约 2MB，旧实现按无损 PNG 编码 960px 照片，单张就可能超过
 * 1MB，多张拼进同一条消息后整行超限，读取时抛
 * "Row too big to fit into CursorWindow"，表现为发图闪退、会话再也打不开或删不掉。
 *
 * 这里统一限制编码体积：截图等 PNG 本就很小，保持无损；照片等 PNG 超限时退化为
 * JPEG 并按需降质/缩小，视觉模型识别效果不受影响。
 */
object ImageDataUri {

    /** 单张图片编码后的体积上限（压缩后的二进制字节数，base64 约放大 4/3）。 */
    const val DEFAULT_MAX_BYTES = 150_000

    /** 交给视觉模型时的最长边。 */
    const val DEFAULT_MAX_DIMENSION = 960

    /** 从相册/相机 URI 读图并编码为 data URI；读取失败返回 null。 */
    fun fromUri(context: Context, uri: Uri, maxBytes: Int = DEFAULT_MAX_BYTES): String? =
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, DEFAULT_MAX_DIMENSION)
            }
            context.contentResolver.openInputStream(uri)?.use { input ->
                val decoded = BitmapFactory.decodeStream(input, null, options) ?: return null
                val bitmap = scaleWithin(decoded, DEFAULT_MAX_DIMENSION)
                try {
                    encode(bitmap, maxBytes)
                } finally {
                    if (bitmap !== decoded) bitmap.recycle()
                    decoded.recycle()
                }
            }
        }.getOrNull()

    /** 把已内联的 data URI 重新编码到目标体积以内；解析失败返回 null。 */
    fun recompress(dataUri: String, maxBytes: Int = DEFAULT_MAX_BYTES): String? =
        runCatching {
            val raw = Base64.decode(dataUri.substringAfter(',', ""), Base64.NO_WRAP)
            if (raw.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, DEFAULT_MAX_DIMENSION)
            }
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, options) ?: return null
            val bitmap = scaleWithin(decoded, DEFAULT_MAX_DIMENSION)
            try {
                encode(bitmap, maxBytes)
            } finally {
                if (bitmap !== decoded) bitmap.recycle()
                decoded.recycle()
            }
        }.getOrNull()

    /**
     * 信息岛：把正文里的内联图片压进单行字节预算，聊天与笔记写入前共用这一道保护。
     *
     * 笔记侧默认不丢图也不截正文（只降画质）；聊天侧为了让坏会话重新可打开才允许丢图/截断。
     */
    fun compactInlineImages(
        content: String,
        maxRowBytes: Int = InlineContentBudget.SAFE_ROW_BYTES,
        dropImagesWhenStillOver: Boolean = false,
        truncateTextWhenStillOver: Boolean = false,
        removedLabel: String = "[图片已移除以修复体积]"
    ): String = InlineContentBudget.compactInlineImages(
        content = content,
        maxRowBytes = maxRowBytes,
        removedLabel = removedLabel,
        compress = { uri, imageBudget ->
            // 单张再小也不能超过编码器自身的画质上限，整页预算只用于在图片多时继续收紧。
            val budget = minOf(imageBudget, DEFAULT_MAX_BYTES)
                .coerceAtLeast(InlineContentBudget.MIN_IMAGE_BYTES)
            recompress(uri, budget)
        },
        dropImagesWhenStillOver = dropImagesWhenStillOver,
        truncateTextWhenStillOver = truncateTextWhenStillOver
    )

    /** 先尝试无损 PNG，超限再逐步降质的 JPEG；保证尽量贴近但不超过 maxBytes。 */
    private fun encode(bitmap: Bitmap, maxBytes: Int): String {
        val png = compress(bitmap, Bitmap.CompressFormat.PNG, 100)
        if (png.size <= maxBytes) return toDataUri(png, "image/png")

        var scaled = bitmap
        var maxSide = max(bitmap.width, bitmap.height)
        var quality = 86
        while (true) {
            val jpeg = compress(scaled, Bitmap.CompressFormat.JPEG, quality)
            if (jpeg.size <= maxBytes) {
                if (scaled !== bitmap) scaled.recycle()
                return toDataUri(jpeg, "image/jpeg")
            }
            when {
                quality > 60 -> quality -= 8
                maxSide > 320 -> {
                    maxSide = (maxSide * 0.8f).toInt().coerceAtLeast(1)
                    val ratio = maxSide.toFloat() / max(bitmap.width, bitmap.height)
                    val next = Bitmap.createScaledBitmap(
                        bitmap,
                        (bitmap.width * ratio).toInt().coerceAtLeast(1),
                        (bitmap.height * ratio).toInt().coerceAtLeast(1),
                        true
                    )
                    if (scaled !== bitmap) scaled.recycle()
                    scaled = next
                    quality = 70
                }
                else -> {
                    // 兜底：极小尺寸的最低画质，确保任何图片都能收敛到安全体积
                    val fallback = compress(scaled, Bitmap.CompressFormat.JPEG, 40)
                    if (scaled !== bitmap) scaled.recycle()
                    return toDataUri(fallback, "image/jpeg")
                }
            }
        }
    }

    private fun toDataUri(bytes: ByteArray, mime: String): String =
        "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun compress(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        val output = ByteArrayOutputStream()
        bitmap.compress(format, quality, output)
        return output.toByteArray()
    }

    private fun sampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= maxDimension || height / (sample * 2) >= maxDimension) {
            sample *= 2
        }
        return sample
    }

    private fun scaleWithin(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val maxSide = max(bitmap.width, bitmap.height)
        if (maxSide <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }
}
