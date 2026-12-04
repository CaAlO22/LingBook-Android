package com.lingji.desktop.data.workflow

import com.lingji.agent.port.WorkflowAssetStore
import com.lingji.core.sync.WorkflowAssetFiles
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopWorkflowAssetsTest {
    @TempDir
    lateinit var directory: File
    private val root get() = File(directory, "workflow_assets")

    @Test
    fun `all Android image formats use v6 assets folder and can be read by shared store`() = runBlocking<Unit> {
        val store: WorkflowAssetStore = DesktopWorkflowAssets(root)
        val shared = WorkflowAssetFiles(root)
        listOf("png", "jpeg", "gif", "bmp", "webp").forEach { format ->
            val bytes = workflowTestImage(format)
            val data = workflowTestDataUri(format, bytes)
            val ref = assertNotNull(store.save("flow", data), format)
            val name = assertNotNull(DesktopWorkflowAssets.fileNameOf(ref))
            assertTrue(WorkflowAssetFiles.isSafeName(name))
            assertContentEquals(bytes, shared.read("flow", name))
            assertTrue(File(root, "flow/assets/$name").isFile)
            assertEquals(data, store.read("flow", ref))
        }
        assertEquals(5, shared.list("flow").size)
        assertFalse(File(root, "workflows").exists())
    }

    @Test
    fun `inline migration accepts legacy base64 whitespace jpg and uppercase while retaining failures`() = runBlocking<Unit> {
        val store = DesktopWorkflowAssets(root)
        val jpeg = workflowTestImage("jpeg")
        val base64 = Base64.getEncoder().encodeToString(jpeg).chunked(20).joinToString("\r\n\t ")
        val valid = "DATA:IMAGE/JPG;BASE64,$base64"
        val invalid = "![旧图](data:image/png;base64,broken)"
        val unknown = "![向量](data:image/svg+xml;base64,PHN2Zy8+)"
        val original = "![预览]($valid)\n$invalid\n$unknown"
        val migrated = store.migrateInlineImages("flow", original)
        assertTrue(migrated.startsWith("![预览](lingji://img/"))
        assertTrue(migrated.contains(invalid))
        assertTrue(migrated.contains(unknown))
        assertEquals(migrated, store.migrateInlineImages("flow", migrated))
        assertEquals(1, WorkflowAssetFiles(root).list("flow").size)
        val displayed = store.resolveForDisplay("flow", migrated)
        assertTrue(displayed.startsWith("![预览](${workflowTestDataUri("jpeg", jpeg)})"))
        assertTrue(displayed.contains(invalid))
        assertEquals(original, store.migrateInlineImages("../bad", original))
    }

    @Test
    fun `sync downloaded asset is readable without migrating or moving it`() = runBlocking<Unit> {
        val bytes = workflowTestImage()
        val downloaded = File(directory, "chunk.bin").apply { writeBytes(bytes) }
        val shared = WorkflowAssetFiles(root)
        assertTrue(shared.putFromFile("synced", "remote.png", downloaded, 12345678L))
        val store = DesktopWorkflowAssets(root)
        assertEquals(workflowTestDataUri("png", bytes), store.read("synced", "LINGJI://IMG/remote.png"))
        assertEquals(12345678L, shared.updatedAt("synced", "remote.png"))
    }

    @Test
    fun `missing image display is readable and never deletes assets`() = runBlocking<Unit> {
        val store = DesktopWorkflowAssets(root)
        val ref = assertNotNull(store.save("flow", workflowTestDataUri()))
        assertEquals("有说明\n〔图示缺失〕", store.resolveForDisplay("flow", "![有说明](lingji://img/gone.png)\n![](lingji://img/missing.png)"))
        store.resolveForDisplay("flow", "不再引用旧图")
        store.migrateInlineImages("flow", "不再引用旧图")
        assertNotNull(store.read("flow", ref))
        val next = assertNotNull(store.save("flow", workflowTestDataUri()))
        assertNotEquals(ref, next)
        assertNotNull(store.read("flow", ref))
        store.delete("flow", ref)
        assertNull(store.read("flow", ref))
        assertNotNull(store.read("flow", next))
        store.deleteWorkflow("flow")
        assertFalse(File(root, "flow").exists())
    }

    @Test
    fun `invalid input or unsafe id never creates files and unsafe deletes preserve other workflows`() = runBlocking<Unit> {
        val store = DesktopWorkflowAssets(root)
        listOf("", ".", "..", "../outside", "/abs", "C:/abs", "CON", "id.").forEach { id ->
            assertNull(store.save(id, workflowTestDataUri()))
        }
        listOf("", "hello", "data:image/png;base64,!!", "data:image/png;base64,AQIDBA==",
            "data:image/svg+xml;base64,PHN2Zy8+", workflowTestDataUri("jpeg", workflowTestImage("png"))).forEach { data ->
            assertNull(store.save("flow", data))
        }
        assertFalse(root.exists())
        val ref = assertNotNull(store.save("flow", workflowTestDataUri()))
        store.deleteWorkflow("../flow")
        store.delete("flow", "lingji://img/../${DesktopWorkflowAssets.fileNameOf(ref)}")
        store.delete("flow", ref.replace("lingji://img/", "file://"))
        assertNotNull(store.read("flow", ref))
        assertNull(store.read("flow", "lingji://img/../secret.png"))
    }

    @Test
    fun `byte and pixel limits reject inputs before writing and keep old file unchanged`() = runBlocking<Unit> {
        val store = DesktopWorkflowAssets(root)
        val ref = assertNotNull(store.save("flow", workflowTestDataUri()))
        val file = File(root, "flow/assets/${DesktopWorkflowAssets.fileNameOf(ref)}")
        val oldBytes = file.readBytes()
        val oldTime = file.lastModified()
        val tooLarge = workflowTestImage().copyOf(WorkflowImageData.MAX_BYTES + 1)
        assertNull(store.save("flow", workflowTestDataUri("png", tooLarge)))
        assertNull(store.save("flow", workflowTestDataUri("png", workflowTestHugePng())))
        val hugeGif = workflowTestImage("gif").apply {
            this[6] = 0x10; this[7] = 0x27; this[8] = 0x10; this[9] = 0x27
        }
        assertNull(store.save("flow", workflowTestDataUri("gif", hugeGif)))
        val hugeWebP = workflowTestImage("webp").apply {
            // VP8 帧宽高（10000 * 10000），无需解码像素即可拒绝。
            this[26] = 0x10; this[27] = 0x27; this[28] = 0x10; this[29] = 0x27
        }
        assertNull(store.save("flow", workflowTestDataUri("webp", hugeWebP)))
        assertContentEquals(oldBytes, file.readBytes())
        assertEquals(oldTime, file.lastModified())
        assertEquals(1, WorkflowAssetFiles(root).list("flow").size)
    }

    @Test
    fun `oversized synced image cannot bypass read limits`() = runBlocking<Unit> {
        val shared = WorkflowAssetFiles(root)
        assertTrue(shared.put("flow", "huge.png", workflowTestHugePng()))
        val store = DesktopWorkflowAssets(root)
        assertNull(store.read("flow", "lingji://img/huge.png"))
        assertEquals("大图", store.resolveForDisplay("flow", "![大图](lingji://img/huge.png)"))
        assertNotNull(shared.file("flow", "huge.png"))
    }
}

internal fun workflowTestImage(format: String = "png"): ByteArray {
    if (format == "webp") return Base64.getDecoder().decode(
        "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoCAAIAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA="
    )
    val image = BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB)
    image.setRGB(0, 0, 0xff112233.toInt())
    return ByteArrayOutputStream().also { check(ImageIO.write(image, format, it)) }.toByteArray()
}

internal fun workflowTestDataUri(format: String = "png", bytes: ByteArray = workflowTestImage(format)): String =
    "data:image/$format;base64,${Base64.getEncoder().encodeToString(bytes)}"

internal fun workflowTestHugePng(): ByteArray = workflowTestImage().apply image@ {
    ByteBuffer.wrap(this).putInt(16, 10000).putInt(20, 10000)
    val crc = CRC32().apply { update(this@image, 12, 17) }.value
    ByteBuffer.wrap(this).putInt(29, crc.toInt())
}
