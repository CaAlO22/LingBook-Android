package com.lingji.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Image as AwtImage
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO

object ChatImages {
    fun fromFile(file: File): String {
        require(file.length() in 1..20L * 1024 * 1024) { "图片文件为空或超过 20 MB" }
        return encode(decode(file.readBytes()))
    }

    fun fromClipboard(): String {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        require(clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) { "剪贴板中没有图片" }
        val image = clipboard.getData(DataFlavor.imageFlavor) as AwtImage
        val width = image.getWidth(null)
        val height = image.getHeight(null)
        require(width > 0 && height > 0 && width.toLong() * height <= 40_000_000) { "图片尺寸过大或无法读取" }
        val buffer = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        buffer.createGraphics().also {
            it.color = java.awt.Color.WHITE
            it.fillRect(0, 0, width, height)
            it.drawImage(image, 0, 0, null)
            it.dispose()
        }
        return encode(buffer)
    }

    fun decode(bytes: ByteArray): BufferedImage {
        require(bytes.size <= 20 * 1024 * 1024) { "图片超过 20 MB" }
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val readers = ImageIO.getImageReaders(input)
            require(readers.hasNext()) { "不支持的图片格式，请使用 PNG 或 JPEG" }
            val reader = readers.next()
            try {
                reader.input = input
                require(reader.getWidth(0).toLong() * reader.getHeight(0) <= 40_000_000) { "图片像素过多" }
                return reader.read(0)
            } finally { reader.dispose() }
        }
    }

    fun encode(image: BufferedImage): String {
        val scale = minOf(1.0, 1280.0 / maxOf(image.width, image.height))
        val scaled = BufferedImage((image.width * scale).toInt().coerceAtLeast(1),
            (image.height * scale).toInt().coerceAtLeast(1), BufferedImage.TYPE_INT_RGB)
        scaled.createGraphics().also { graphics ->
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, scaled.width, scaled.height)
            graphics.drawImage(image, 0, 0, scaled.width, scaled.height, null)
            graphics.dispose()
        }
        val bytes = ByteArrayOutputStream().also { ImageIO.write(scaled, "jpg", it) }.toByteArray()
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes)
    }
}

@Composable
fun ChatImage(uri: String, modifier: Modifier = Modifier, page: Boolean = false) {
    val image by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                require(uri.startsWith("data:image/", ignoreCase = true) && uri.length <= 28 * 1024 * 1024)
                val bytes = Base64.getDecoder().decode(uri.substringAfter(',').filterNot(Char::isWhitespace))
                if (uri.startsWith("data:image/webp;", ignoreCase = true)) {
                    com.lingji.desktop.data.workflow.WorkflowImageData.validate(bytes, "image/webp")
                    org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
                } else ChatImages.decode(bytes).toComposeImageBitmap()
            }.getOrNull()
        }
    }
    image?.let {
        val size = if (page) modifier.fillMaxWidth() else modifier.widthIn(max = 600.dp).heightIn(max = 320.dp)
        Image(it, "附图", size, contentScale = if (page) ContentScale.Inside else ContentScale.Fit)
    }
        ?: Text("图片加载中或格式不可用", color = InkSoft)
}
