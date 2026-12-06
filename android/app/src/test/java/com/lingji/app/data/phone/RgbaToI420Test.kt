package com.lingji.app.data.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * RGBA → I420 的纯 JVM 单测。
 *
 * 统一采集链路之后这里是**唯一**的编码路：一路显示只有一条输出 Surface，它必须留给
 * ImageReader（截图与自愈探针都靠它），编码器只能吃 byte-buffer。
 * 它在模拟器上验不了画面——MuMu 的 MediaCodec 收不到应用写进去的字节，
 * 所以颜色空间的正确性只能靠这里的系数、色度取样、stride 填充、旋转摆位与奇数边界钉住：
 * 一旦算错，真机上拿到的就是偏色、带绿边、或者转屏后躺着的录屏，而现场很难一眼看出来源。
 *
 * 参考值取自 BT.601 有限范围的整数近似式（各项系数和 220/0/0，`shr 8` + 偏移 16/128）：
 * 白 235/128/128、黑 16/128/128、红 82/90/240、黄 210/16/146。
 */
class RgbaToI420Test {

    @Test
    fun `纯白落在有限范围顶点`() {
        val out = convertSolid(4, 4, WHITE, stride = 4, sliceHeight = 4)
        assertEquals(235, out[0].toInt() and 0xff)
        assertEquals(235, out[1].toInt() and 0xff)
        assertEquals(128, out[16].toInt() and 0xff) // U 平面起点 = stride*sliceHeight
        assertEquals(128, out[20].toInt() and 0xff) // V 平面起点再加 cStride*cSlice
    }

    @Test
    fun `纯黑是 16 而不是 0`() {
        val out = convertSolid(4, 4, BLACK, 4, 4)
        assertEquals(16, out[0].toInt() and 0xff)
        assertEquals(128, out[16].toInt() and 0xff)
        assertEquals(128, out[20].toInt() and 0xff)
    }

    /**
     * 纯红：U=90 偏低、V=240 偏高。
     *
     * 红色专门用来钉「R 与 B 互换」这类错误——写反后 V 会从 240 掉到 90，
     * 而画面上的偏差只是很轻微的青红倾向，肉眼在现场几乎判不出来。
     */
    @Test
    fun `纯红的色度符号没有写反`() {
        val out = convertSolid(2, 2, RED, 2, 2)
        assertEquals(82, out[0].toInt() and 0xff)
        assertEquals(90, out[4].toInt() and 0xff) // U
        assertEquals(240, out[5].toInt() and 0xff) // V
    }

    /** 黄色：U 触底（16）、V=146，同时覆盖 R 与 G 的权重方向。 */
    @Test
    fun `黄色把 U 压到最低`() {
        val out = convertSolid(2, 2, YELLOW, 2, 2)
        assertEquals(210, out[0].toInt() and 0xff)
        assertEquals(16, out[4].toInt() and 0xff)
        assertEquals(146, out[5].toInt() and 0xff)
    }

    /** G 的亮度权重（129）明显高于 R（66）与 B（25）。 */
    @Test
    fun `绿色亮度高于红蓝`() {
        val green = lumaOf(0xFF00FF00.toInt())
        val red = lumaOf(RED)
        val blue = lumaOf(0xFF0000FF.toInt())
        assertEquals(144, green)
        assertTrue("绿 $green 应高于红 $red", green > red)
        assertTrue("绿 $green 应高于蓝 $blue", green > blue)
    }

    /** 单色画面每像素应得到同样的 Y，否则说明像素索引有错位。 */
    @Test
    fun `单色画面的亮度平面是均匀的`() {
        val width = 6
        val height = 4
        val stride = 8
        val sliceHeight = 4
        val out = convertSolid(width, height, 0xFF4080C0.toInt(), stride, sliceHeight)
        val expected = out[0].toInt() and 0xff
        for (i in 0 until stride * sliceHeight) {
            assertEquals("Y 平面第 $i 字节不一致", expected, out[i].toInt() and 0xff)
        }
    }

    /** 编码器的 stride 常大于画面宽度：行内填充列复制边缘像素，不能留随机值。 */
    @Test
    fun `行内填充列复制最后一个真实像素`() {
        val width = 4
        val height = 2
        val stride = 6
        val pixels = IntArray(width * height) { WHITE }
        pixels[3] = BLACK // 第一行末尾
        pixels[7] = RED // 第二行末尾
        val out = ByteArray(stride * height * 3 / 2)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight = 2, out = out)

        assertEquals(235, out[2].toInt() and 0xff)
        assertEquals(16, out[3].toInt() and 0xff)
        // 填充列 4、5 取的是本行最后一个真实像素（黑），而不是固定的中性值
        assertEquals(16, out[4].toInt() and 0xff)
        assertEquals(16, out[5].toInt() and 0xff)
        // 第二行末尾是纯红，Y=82，填充列同样复制它
        assertEquals(82, out[stride + 3].toInt() and 0xff)
        assertEquals(82, out[stride + 4].toInt() and 0xff)
        assertEquals(82, out[stride + 5].toInt() and 0xff)
    }

    /** sliceHeight 多出来的整行取中性亮度，色度多余行取 128。 */
    @Test
    fun `超出画面的填充行取中性值`() {
        val stride = 2
        val out = convertSolid(2, 2, WHITE, stride, sliceHeight = 4)
        assertEquals(235, out[0].toInt() and 0xff)
        assertEquals(235, out[1].toInt() and 0xff)
        assertEquals(16, out[4].toInt() and 0xff) // 填充行 2
        assertEquals(16, out[7].toInt() and 0xff) // 填充行 3
        assertEquals(128, out[9].toInt() and 0xff) // U 填充行（uPlaneStart=8，cStride=1）
        assertEquals(128, out[11].toInt() and 0xff) // V 填充行（vPlaneStart=10）
    }

    /**
     * 奇数宽高时，右/下边缘的色度块只按实际存在的像素平均。
     *
     * 若按固定 4 个像素除，凭空多出的 0 会把色度拉向绿色（U/V 一起往下掉）。
     */
    @Test
    fun `奇数宽度的边缘色度按实际像素数平均`() {
        val width = 3
        val height = 3
        val stride = 4
        val pixels = IntArray(width * height) { YELLOW }
        val out = ByteArray(stride * 4 * 3 / 2)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight = 4, out = out)

        assertEquals(210, out[0].toInt() and 0xff)
        assertEquals(210, out[8].toInt() and 0xff) // 右下角那个孤立像素（第 2 行第 2 列）
        val uStart = stride * 4 // 16
        val vStart = uStart + (stride / 2) * 2 // cStride=2, cSlice=2
        // 完整的 2x2 块
        assertEquals(16, out[uStart].toInt() and 0xff)
        assertEquals(146, out[vStart].toInt() and 0xff)
        // 越界的最后一块（col=1,row=1）也必须是同样的黄色，而不是被黑像素稀释
        assertEquals(16, out[uStart + 3].toInt() and 0xff)
        assertEquals(146, out[vStart + 3].toInt() and 0xff)
    }

    /** rowStride 的填充字节必须跳过，否则整幅画面会向右倾斜。 */
    @Test
    fun `跳过 rowStride 的填充列`() {
        val width = 2
        val height = 2
        val rowStride = width * 4 + 8
        val buffer = ByteBuffer.allocate(rowStride * height).order(ByteOrder.LITTLE_ENDIAN)
        putRgba(buffer, 0, 255, 0, 0)
        putRgba(buffer, 4, 255, 255, 255)
        putRgba(buffer, rowStride, 0, 255, 0)
        putRgba(buffer, rowStride + 4, 0, 0, 255)
        // 填充区故意写满红，没跳过的话会污染像素
        for (i in rowStride * 2 - 8 until rowStride * 2) buffer.put(i, 255.toByte())

        val dst = IntArray(width * height)
        RgbaToI420.readRows(buffer, width, height, rowStride, pixelStride = 4, dst = dst)
        assertEquals(RED, dst[0])
        assertEquals(WHITE, dst[1])
        assertEquals(0xFF00FF00.toInt(), dst[2])
        assertEquals(0xFF0000FF.toInt(), dst[3])
    }

    /** pixelStride 不是 4 时走逐字节路径，结果应与紧凑路径一致。 */
    @Test
    fun `逐字节路径处理非紧凑 pixelStride`() {
        val width = 2
        val pixelStride = 8
        val rowStride = width * pixelStride
        val buffer = ByteBuffer.allocate(rowStride)
        putRgba(buffer, 0, 255, 0, 0)
        putRgba(buffer, pixelStride, 0, 0, 255)

        val dst = IntArray(width)
        RgbaToI420.readRows(buffer, width, height = 1, rowStride, pixelStride, dst)
        assertEquals(RED, dst[0])
        assertEquals(0xFF0000FF.toInt(), dst[1])
    }

    /** ImageReader 的 RGBA_8888 是小端内存序，读出来必须是 ARGB 打包而不是 ABGR。 */
    @Test
    fun `小端平面读出的整数是 ARGB 打包`() {
        val buffer = ByteBuffer.allocate(4)
        buffer.put(0, 10.toByte()) // R
        buffer.put(1, 20.toByte()) // G
        buffer.put(2, 30.toByte()) // B
        buffer.put(3, 255.toByte()) // A
        val dst = IntArray(1)
        RgbaToI420.readRows(buffer, 1, 1, 4, 4, dst)
        assertEquals(0xFF0A141E.toInt(), dst[0])
        assertEquals(10, (dst[0] shr 16) and 0xff)
        assertEquals(30, dst[0] and 0xff)
    }

    /** `convert` 只是两步的串联，行为应与分别调用一致（缓存复用路径靠它）。 */
    @Test
    fun `convert 与分步调用结果相同`() {
        val width = 8
        val height = 6
        val rowStride = width * 4 + 16
        val stride = 10
        val sliceHeight = 8
        val src = ByteBuffer.allocate(rowStride * height).order(ByteOrder.LITTLE_ENDIAN)
        for (row in 0 until height) {
            for (col in 0 until width) {
                putRgba(src, row * rowStride + col * 4, (col * 30) % 256, (row * 40) % 256, 128)
            }
        }

        val direct = ByteArray(stride * sliceHeight * 3 / 2)
        val split = ByteArray(stride * sliceHeight * 3 / 2)
        RgbaToI420.convert(src, width, height, rowStride, 4, stride, sliceHeight, IntArray(width * height), direct)
        val pixels = IntArray(width * height)
        RgbaToI420.readRows(src, width, height, rowStride, 4, pixels)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight, split)
        assertArrayEqualsish(direct, split)
    }

    /** 缓冲复用（每帧新建IntArray）与固定缓冲的结果一致，确保没有残留污染真实像素区。 */
    @Test
    fun `复用缓冲不会被上一帧污染`() {
        val width = 4
        val height = 4
        val stride = 4
        val sliceHeight = 4
        val pixels = IntArray(width * height) { WHITE }
        val out = ByteArray(stride * sliceHeight * 3 / 2)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight, out)
        pixels.fill(BLACK)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight, out)
        assertEquals(16, out[0].toInt() and 0xff)
        assertEquals(16, out[15].toInt() and 0xff)
        assertEquals(128, out[16].toInt() and 0xff)
        assertEquals(128, out[23].toInt() and 0xff)
    }

    // ------------------------------------------------------------ 统一链路的摆位

    /**
     * 帧几何与编码几何一致（正常情况）时逐行整块搬：
     * 必须**每个像素都被覆写**，否则静止屏幕上的旧帧残影会混进新画面。
     */
    @Test
    fun `几何一致时整块搬运且不残留上一帧`() {
        val width = 6
        val height = 4
        val src = IntArray(width * height) { (it % 255) or (0xFF shl 24) }
        val dst = IntArray(width * height) { 0x12345678 }
        RgbaToI420.fitPixels(
            src, width, height, dst, width, height,
            ScreenRecordingPolicy.FitRect(0, 0, width, height)
        )
        assertEquals(src.toList(), dst.toList())
        assertTrue("不能有未覆写的残影像素", dst.none { it == 0x12345678 })
    }

    /** 摆位带偏移时：内容落在矩形内，矩形外一律是确定的填充色（不能是上一帧的垃圾）。 */
    @Test
    fun `居中偏移的内容两侧填黑`() {
        // 2x1 的画面摆进 4x1 画布：等比且高度已满，只能左右各留一格
        val src = intArrayOf(RED, BLUE)
        val dst = IntArray(4) { 0x12345678 }
        RgbaToI420.fitPixels(src, 2, 1, dst, 4, 1, ScreenRecordingPolicy.FitRect(1, 0, 2, 1))
        assertEquals(0xFF000000.toInt(), dst[0])
        assertEquals(RED, dst[1])
        assertEquals(BLUE, dst[2])
        assertEquals(0xFF000000.toInt(), dst[3])
    }

    /**
     * 旋转后的帧（宽高对调）等比居中摆进固定画布，上下留黑边。
     * 这是统一链路里唯一的重采样场景：编码尺寸起录后不能再改（切段被禁止）。
     */
    @Test
    fun `旋转后的帧等比摆进固定画布且黑边是纯黑`() {
        val frame = 8 to 4
        val canvas = ScreenRecordingPolicy.EncoderSize(4, 8)
        val src = IntArray(frame.first * frame.second) { WHITE }
        val dst = IntArray(canvas.pixels) { 0x12345678 }
        val fit = ScreenRecordingPolicy.fitForFrameSize(canvas.width, canvas.height, frame.first, frame.second)
        RgbaToI420.fitPixels(src, frame.first, frame.second, dst, canvas.width, canvas.height, fit)
        // 内容区必须全白
        for (y in fit.y until fit.y + fit.height) {
            for (x in fit.x until fit.x + fit.width) {
                assertEquals("内容区 ($x,$y) 丢了", WHITE, dst[y * canvas.width + x])
            }
        }
        // 顶边留黑，且转成 I420 后是有限范围的黑（Y=16、U=V=128），不是 0
        assertEquals(0xFF000000.toInt(), dst[0])
        val out = ByteArray(canvas.width * canvas.height * 3 / 2)
        RgbaToI420.writeI420(dst, canvas.width, canvas.height, canvas.width, canvas.height, out)
        assertEquals(16, out[0].toInt() and 0xff)
        assertEquals(128, out[canvas.width * canvas.height].toInt() and 0xff)
    }

    /** 摆位退化（非法尺寸）时整块画布都是填充色，不会写出未初始化像素。 */
    @Test
    fun `空帧只留下确定的填充色`() {
        val dst = IntArray(6) { 0x12345678 }
        RgbaToI420.fitPixels(IntArray(0), 0, 0, dst, 3, 2, ScreenRecordingPolicy.FitRect(0, 0, 0, 0))
        assertTrue(dst.all { it == 0xFF000000.toInt() })
    }

    // ------------------------------------------------------------ 辅助

    private fun convertSolid(width: Int, height: Int, argb: Int, stride: Int, sliceHeight: Int): ByteArray {
        val pixels = IntArray(width * height) { argb }
        val out = ByteArray(stride * sliceHeight * 3 / 2)
        RgbaToI420.writeI420(pixels, width, height, stride, sliceHeight, out)
        return out
    }

    private fun lumaOf(argb: Int): Int = convertSolid(2, 2, argb, 2, 2)[0].toInt() and 0xff

    private fun putRgba(buffer: ByteBuffer, at: Int, r: Int, g: Int, b: Int) {
        buffer.put(at, r.toByte())
        buffer.put(at + 1, g.toByte())
        buffer.put(at + 2, b.toByte())
        buffer.put(at + 3, 0xFF.toByte())
    }

    private fun assertArrayEqualsish(a: ByteArray, b: ByteArray) {
        assertEquals(a.size, b.size)
        for (i in a.indices) assertEquals("第 $i 字节不同", a[i], b[i])
    }

    private companion object {
        val WHITE: Int = 0xFFFFFFFF.toInt()
        val BLACK: Int = 0xFF000000.toInt()
        val RED: Int = 0xFFFF0000.toInt()
        val BLUE: Int = 0xFF0000FF.toInt()
        val YELLOW: Int = 0xFFFFFF00.toInt()
    }
}
