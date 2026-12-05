package com.lingji.app.data.phone

/**
 * RGBA_8888 → I420（YUV420P）转换，供录制的**降级编码路**使用。
 *
 * 为什么需要它：VirtualDisplay 镜像出来的帧是 RGBA（截图路径同理），而 H.264 编码器
 * 吃 byte-buffer 输入时要的是 planar YUV。首选路径是把编码器自己的 input surface
 * 直接挂到虚拟屏上（零拷贝、零转换，见 [ScreenRecorder]），只有那条路建不起来时
 * 才退到这里自己算颜色空间。
 *
 * **这条路在模拟器上验不了画面**：MuMu 的 MediaCodec 收不到应用写进去的字节
 * （喂进去的 `.yuv` 用 ffmpeg 解出来是正确截图，编出来的码流却是纯色/噪声），
 * 所以这里的正确性靠纯 JVM 单测钉住——系数表、色度 2x2 平均、stride 填充行、
 * 边界奇数宽高，全都是能算清楚也测得清楚的东西。
 *
 * 取 BT.601 有限范围（16–235）的整数近似式，与 `libyuv`/JPEG 常用实现一致：
 * 各项系数和为 220/0/0，配合 `shr 8` 与 +16/+128 偏移，结果天然落在
 * Y∈[16,235]、U/V∈[16,240]，不需要再逐像素夹取。
 */
internal object RgbaToI420 {

    /** 中性色度值（I420 里 128 = 无色偏）；写成 Byte 以免字面量越界。 */
    private val NEUTRAL_CHROMA: Byte = 128.toByte()

    /**
     * 从 Image 的像素平面里按行读出 `width × height` 个 ARGB 整数，**跳过 rowStride 的填充列**。
     *
     * 镜像帧的 pixelStride 恒为 4，但 rowStride 常比 `width*4` 大（对齐到 64/128 字节）；
     * 直接整块读会把填充字节当成像素，画面上表现为向右倾斜的斜纹——所以逐行定位。
     * pixelStride 不是 4 时按单字节取，慢但正确。
     */
    fun readRows(
        source: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        dst: IntArray
    ) {
        require(dst.size >= width * height) { "dst 太小：${dst.size} < ${width * height}" }
        val buffer = source.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var at = 0
        for (row in 0 until height) {
            buffer.position(row * rowStride)
            if (pixelStride == 4) {
                for (col in 0 until width) {
                    val little = buffer.int
                    // 平面是内存序直读：小端下 0xAABBGGRR 需要的 R/G/B 要按字节还原
                    val r = little and 0xff
                    val g = (little shr 8) and 0xff
                    val b = (little shr 16) and 0xff
                    dst[at++] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                }
            } else {
                for (col in 0 until width) {
                    val base = col * pixelStride
                    val r = buffer.get(base).toInt() and 0xff
                    val g = buffer.get(base + 1).toInt() and 0xff
                    val b = buffer.get(base + 2).toInt() and 0xff
                    dst[at++] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
    }

    /**
     * 把 `width × height` 个 ARGB 像素写成 I420：Y 平面 `stride × sliceHeight`，
     * 其后依次是 U、V 平面（各 `stride/2 × sliceHeight/2`）。
     *
     * 编码器报上来的 stride/sliceHeight 往往大于画面本身，多出来的填充不能留随机值：
     * 行内填充复制边缘像素（避免绿边），整行/整平面填充取中性值（Y=16、U=V=128）。
     */
    fun writeI420(
        pixels: IntArray,
        width: Int,
        height: Int,
        stride: Int,
        sliceHeight: Int,
        out: ByteArray
    ) {
        require(stride >= width) { "stride($stride) 不能小于 width($width)" }
        require(sliceHeight >= height) { "sliceHeight($sliceHeight) 不能小于 height($height)" }
        val yPlane = stride.toLong() * sliceHeight
        val cStride = stride / 2
        val cSlice = sliceHeight / 2
        val uPlaneStart = yPlane.toInt()
        val vPlaneStart = uPlaneStart + cStride * cSlice
        require(out.size >= vPlaneStart + cStride * cSlice) {
            "输出缓冲太小：${out.size} < ${vPlaneStart + cStride * cSlice}"
        }

        // ---- Y ----
        for (row in 0 until sliceHeight) {
            val rowStart = row * stride
            if (row >= height) {
                out.fill(16, rowStart, rowStart + stride)
                continue
            }
            var src = row * width
            var dst = rowStart
            val srcEnd = src + width
            var last = 16
            while (src < srcEnd) {
                val p = pixels[src]
                val y = luma((p shr 16) and 0xff, (p shr 8) and 0xff, p and 0xff)
                out[dst++] = y
                last = y.toInt() and 0xff
                src++
            }
            out.fill(last.toByte(), dst, rowStart + stride)
        }

        // ---- U / V（色度按 2x2 块先平均 RGB 再转换，比平均 YUV 值更准）----
        val chromaW = (width + 1) / 2
        val chromaH = (height + 1) / 2
        for (row in 0 until cSlice) {
            val uRow = uPlaneStart + row * cStride
            val vRow = vPlaneStart + row * cStride
            if (row >= chromaH) {
                out.fill(NEUTRAL_CHROMA, uRow, uRow + cStride)
                out.fill(NEUTRAL_CHROMA, vRow, vRow + cStride)
                continue
            }
            val sourceRow = row * 2
            var col = 0
            var lastU: Byte = NEUTRAL_CHROMA
            var lastV: Byte = NEUTRAL_CHROMA
            while (col < cStride) {
                if (col >= chromaW) {
                    out[uRow + col] = lastU
                    out[vRow + col] = lastV
                    col++
                    continue
                }
                val avg = blockAverage(pixels, width, height, sourceRow, col * 2)
                val r = (avg shr 16) and 0xff
                val g = (avg shr 8) and 0xff
                val b = avg and 0xff
                val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
                out[uRow + col] = u
                out[vRow + col] = v
                lastU = u
                lastV = v
                col++
            }
        }
    }

    /** 一步到位：读出像素再写 I420；[pixels] 与 [out] 由调用方复用，避免每帧重新分配。 */
    fun convert(
        source: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        stride: Int,
        sliceHeight: Int,
        pixels: IntArray,
        out: ByteArray
    ) {
        readRows(source, width, height, rowStride, pixelStride, pixels)
        writeI420(pixels, width, height, stride, sliceHeight, out)
    }

    private fun luma(r: Int, g: Int, b: Int): Byte =
        ((((66 * r + 129 * g + 25 * b + 128) shr 8) + 16) and 0xff).toByte()

    /**
     * 2x2 块的 R/G/B 平均值，打包成 `0xAARRGGBB`（与 readRows 产出的像素同格式）。
     *
     * 块在右/下边缘越界时只统计存在的像素：奇数宽高的最后一列/行若按 4 个像素除，
     * 色度会被凭空多出来的 0 拉向绿色。
     */
    private fun blockAverage(pixels: IntArray, width: Int, height: Int, row: Int, col: Int): Int {
        var r = 0
        var g = 0
        var b = 0
        var count = 0
        var y = row
        while (y < row + 2 && y < height) {
            var x = col
            while (x < col + 2 && x < width) {
                val p = pixels[y * width + x]
                r += (p shr 16) and 0xff
                g += (p shr 8) and 0xff
                b += p and 0xff
                count++
                x++
            }
            y++
        }
        return ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
    }
}
